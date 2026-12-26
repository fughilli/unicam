package dev.unicam.thermal

import android.content.Context
import android.graphics.RectF
import android.util.Log
import android.util.Size
import dev.unicam.Lens
import dev.unicam.Settings
import dev.unicam.VideoMath
import dev.unicam.usb.Shutter
import dev.unicam.usb.ThermalCamera
import dev.unicam.usb.ThermalSensor
import dev.unicam.usb.UsbCamera
import dev.unicam.usb.UsbCameraDriver
import dev.unicam.usb.UsbCameraLink
import dev.unicam.usb.UsbCameras
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import kotlin.math.hypot

enum class ThermalMode(val label: String) { OFF("Off"), OVERLAY("Overlay"), EDGES("Overlay + edges"), THERMAL("Thermal only") }

enum class Link { NONE, STARTING, LIVE }

data class ThermalState(
    val link: Link = Link.NONE,
    val message: String? = null,
    val calibrating: Boolean = false,
    /** Metres to the subject that the overlay is lined up for; null when very far or unknown. */
    val distance: Float? = null,
    /** Where [distance] comes from, in words. */
    val source: String = "",
    /** About the connected camera. */
    val camera: String = "",
    val range: ClosedFloatingPointRange<Float> = -20f..550f,
    val hasShutter: Boolean = false,
)

/** A measuring point, in thermal pixels so that it stays on the heat it reads. */
data class Spot(val id: Int, val x: Double, val y: Double)

/** Runs a USB thermal camera and turns its frames into what the screen, video and photos show. */
class Thermal(context: Context) {
    private val _state = MutableStateFlow(ThermalState())
    val state: StateFlow<ThermalState> = _state
    private val _spots = MutableStateFlow<List<Spot>>(emptyList())
    val spots: StateFlow<List<Spot>> = _spots

    /** The newest picture, corrected for emissivity. */
    @Volatile var image: ThermalImage? = null
        private set

    private class Scene(val settings: Settings, val lens: Lens)
    @Volatile private var scene: Scene? = null
    /** While lining the cameras up, the plain camera picture shows with the thermal one inset. */
    @Volatile var aligning = false
    /** Clockwise turn from the sensor image to upright labels. */
    @Volatile var hudRotation = 90

    // ---- Connection ----

    /** Held while a frame is shown, so that one in the works cannot bring back a camera that has just gone. */
    private val publishing = Any()

    private val link = UsbCameraLink(context, UsbCameras.drivers, object : UsbCameraLink.User {
        override fun onStarting(driver: UsbCameraDriver) { _state.value = ThermalState(Link.STARTING, camera = driver.name) }
        override fun onStopped(message: String?) = synchronized(publishing) { image = null; picture = null; _state.value = ThermalState(message = message) }
        override fun stream(driver: UsbCameraDriver, camera: UsbCamera, running: () -> Boolean) = when (camera) {
            is ThermalCamera -> run(driver, camera, running)
        }
    })

    fun setActive(on: Boolean) = link.setActive(on)
    fun retry() = link.retry()

    /** The camera's id and sensor. Kept when it is unplugged, so that an alignment in progress can still be saved. */
    private class Source(val id: String, val sensor: ThermalSensor)
    @Volatile private var source: Source? = null
    @Volatile private var calibrateNow = false

    private fun run(driver: UsbCameraDriver, camera: ThermalCamera, running: () -> Boolean) {
        if (source?.id != driver.id) _spots.value = emptyList()
        source = Source(driver.id, camera.sensor)
        tableKey = null; low = Float.NaN; high = Float.NaN; calibrateNow = false
        _state.update { it.copy(range = camera.range, hasShutter = camera.shutter != null) }
        var worker: Thread? = null
        var frames = 0
        try {
            while (running()) {
                val raw = camera.readFrame()
                if (!running()) break
                if (frames++ == 0) {
                    Log.i(TAG, "streaming from ${driver.name}")
                    worker = camera.shutter?.let { s -> Thread({ keepCalibrated(s, running) }, "thermal-shutter").apply { start() } }
                }
                synchronized(publishing) { if (running()) onFrame(camera, raw, frames) }
            }
        } finally {
            // Before the camera is closed under it.
            worker?.interrupt()
            runCatching { worker?.join(3500) }
        }
    }

    private fun keepCalibrated(shutter: Shutter, running: () -> Boolean) {
        val start = System.nanoTime()
        val warmUp = shutter.warmUpSec
        var next = 0
        try {
            while (running()) {
                val age = (System.nanoTime() - start) / 1e9
                val due = age >= (warmUp.getOrNull(next) ?: ((warmUp.lastOrNull() ?: 0) + (next - warmUp.size + 1) * shutter.steadySec))
                if (due) next++
                if (calibrateNow || due && scene?.settings?.thermalAutoCalibrate != false) {
                    calibrateNow = false
                    _state.update { it.copy(calibrating = true) }
                    try { shutter.calibrate() } finally { _state.update { it.copy(calibrating = false) } }
                }
                Thread.sleep(100)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) { Log.w(TAG, "calibrate", e) }
    }

    fun calibrate() { calibrateNow = true }

    // ---- Geometry ----

    fun configure(s: Settings, l: Lens) { scene = Scene(s, l) }

    val distance = Distance()

    fun onFocus(lens: Float, laser: FloatArray?) {
        distance.onFrame(lens, laser)
        if (_state.value.source != distance.source) _state.update { it.copy(source = distance.source) }
    }

    private fun Settings.diopters() = if (thermalDistance > 0) 1.0 / thermalDistance else distance.single.toDouble()

    private fun rays(sc: Scene) = sc.lens.intrinsics(sc.settings.width.toDouble() / sc.settings.height, sc.settings.zoom.toDouble()).inverse()

    /** Both pictures as they are now, for lining them up. */
    fun pair(luma: FloatArray, w: Int, h: Int): ViewPair? {
        val sc = scene ?: return null
        return ViewPair(luma, w, h, image ?: return null, distance.measured.toDouble(), rays(sc), distance.zones, distance.field)
    }

    /** Direction in front of the phone camera for a point in its picture. */
    fun ray(u: Double, v: Double): Pair<Double, Double>? = scene?.let { rays(it).map(u, v) }

    /** The current pose after the overlay is moved from one place in the picture to another (0..1, sensor orientation). */
    fun nudged(from: Pair<Float, Float>, to: Pair<Float, Float>, scale: Float, twist: Double): ThermalPose? {
        val sc = scene ?: return null
        val a = ray(from.first.toDouble(), from.second.toDouble()) ?: return null
        val b = ray(to.first.toDouble(), to.second.toDouble()) ?: return null
        return ThermalGeometry.nudge(pose(sc.settings, sc.lens) ?: return null, overlay()?.depth(from.first.toDouble(), from.second.toDouble()) ?: sc.settings.diopters(), a, b, scale.toDouble(), twist)
    }

    // Poses are kept for each pair of USB camera and phone lens.
    private fun key(l: Lens) = source?.let { "${it.id}|${l.key}" }

    /** The alignment made for this lens and the connected camera. */
    fun savedPose(s: Settings, l: Lens): ThermalPose? = s.thermalPoses[key(l)]?.takeIf { p -> source?.sensor.let { it?.width == p.sensor.width && it.height == p.sensor.height } }
    fun savePose(s: Settings, l: Lens, p: ThermalPose): Settings = key(l)?.let { s.copy(thermalPoses = s.thermalPoses + (it to p)) } ?: s
    /** Where the module probably is. Null until a camera has been connected. */
    fun guess(l: Lens, turn: Int = 0): ThermalPose? = source?.let { ThermalGeometry.guess(l.sensorOrientation, turn, it.sensor) }
    fun pose(s: Settings, l: Lens): ThermalPose? = savedPose(s, l) ?: guess(l)

    /** From the phone camera's picture to thermal pixels, as currently shown. */
    fun overlay(): Overlay? {
        val sc = scene ?: return null
        val s = sc.settings
        val pose = pose(s, sc.lens) ?: return null
        val rays = rays(sc)
        if (s.thermalMode == ThermalMode.THERMAL)
            return Overlay(ThermalGeometry.fit(s.width.toDouble() / s.height, pose.turn, s.zoom.toDouble(), pose.sensor), DoubleArray(3), rays, null, 0.0)
        val grid = distance.field?.takeIf { s.thermalDistance <= 0f }
        return Overlay(ThermalGeometry.rayToThermal(pose, 0.0) * rays, ThermalGeometry.shift(pose), rays, grid, if (grid != null) distance.offset.toDouble() else s.diopters())
    }

    val opacity get() = scene?.settings?.thermalOpacity ?: 1f
    val mode get() = scene?.settings?.thermalMode ?: ThermalMode.OFF
    val palette get() = scene?.settings?.palette ?: Palette.IRON

    /** The alignment inset: its place in the upright picture (left, top, right, bottom), and that picture to thermal pixels. */
    fun inset(frame: Size): Pair<RectF, Mat3>? {
        val sc = scene ?: return null
        val (sensor, turn) = pose(sc.settings, sc.lens) ?: return null
        val rot = hudRotation
        fun at(x: Double, y: Double): Pair<Double, Double> {
            val (u, v) = VideoMath.uprightToSensor(x.toFloat(), y.toFloat(), rot)
            val (tu, tv) = VideoMath.turned(u, v, turn)
            return tu.toDouble() * sensor.width to tv.toDouble() * sensor.height
        }
        val upright = if (rot % 180 != 0) Size(frame.height, frame.width) else frame
        val tall = (rot / 90 + turn) % 2 != 0
        val w = if (tall) 0.36f else 0.48f
        val shape = sensor.height.toFloat() / sensor.width
        val h = w * upright.width / upright.height * if (tall) 1 / shape else shape
        val box = RectF(0.02f, 0.97f - h, 0.02f + w, 0.97f)
        val place = Mat3.of(1.0 / w, 0.0, -box.left / w.toDouble(), 0.0, 1.0 / h, -box.top / h.toDouble(), 0.0, 0.0, 1.0)
        return box to Mat3.affine(at(0.0, 0.0), at(1.0, 0.0), at(0.0, 1.0)) * place
    }

    // ---- Spots ----

    /** Adds a spot at a point in the picture (0..1, sensor orientation), or removes the one already there. */
    fun toggleSpot(u: Float, v: Float) {
        val near = spotNear(u, v)
        if (near != null) { _spots.update { l -> l.filter { it.id != near } }; return }
        val (x, y) = overlay()?.map(u.toDouble(), v.toDouble()) ?: return
        if (image?.at(x, y) == null || _spots.value.size >= 9) return
        val id = (1..9).first { n -> _spots.value.none { it.id == n } }
        _spots.update { it + Spot(id, x, y) }
    }

    fun spotNear(u: Float, v: Float): Int? {
        val (x, y) = overlay()?.map(u.toDouble(), v.toDouble()) ?: return null
        return _spots.value.minByOrNull { hypot(it.x - x, it.y - y) }?.takeIf { hypot(it.x - x, it.y - y) < 9 * (source?.sensor?.scale ?: 1.0) }?.id
    }

    fun moveSpot(id: Int, u: Float, v: Float) {
        val (x, y) = overlay()?.map(u.toDouble(), v.toDouble()) ?: return
        if (image?.at(x, y) == null) return
        _spots.update { l -> l.map { if (it.id == id) Spot(id, x, y) else it } }
    }

    fun clearSpots() { _spots.value = emptyList() }

    // ---- Frames ----

    private var tableKey: Pair<Float, Float>? = null
    private var table = FloatArray(0)
    private var low = Float.NaN
    private var high = Float.NaN

    /** Palette positions of a picture's pixels. A new object for each picture. */
    class Picture(val shades: ByteArray, val w: Int, val h: Int)
    @Volatile var picture: Picture? = null
        private set
    val hud = ThermalHud()

    private fun onFrame(camera: ThermalCamera, raw: ShortArray, n: Int) {
        val s = scene?.settings ?: return
        val key = s.emissivity to s.reflectedC
        if (key != tableKey) { table = Heat.table(s.emissivity, s.reflectedC, camera::celsius); tableKey = key }
        val img = ThermalImage(FloatArray(raw.size) { table[raw[it].toInt() and 0xffff] }, camera.sensor.width, camera.sensor.height)
        if (s.thermalLock) { low = s.thermalLow; high = s.thermalHigh } else {
            var (lo, hi) = img.range()
            // A flat scene would otherwise be stretched into pure noise.
            if (hi - lo < MIN_SPAN) { val mid = (lo + hi) / 2; lo = mid - MIN_SPAN / 2; hi = mid + MIN_SPAN / 2 }
            low = if (low.isNaN()) lo else low + (lo - low) * 0.15f
            high = if (high.isNaN()) hi else high + (hi - high) * 0.15f
        }
        val scale = 255 / (high - low).coerceAtLeast(0.1f)
        picture = Picture(ByteArray(raw.size) { ((img.celsius[it] - low) * scale).coerceIn(0f, 255f).toInt().toByte() }, img.w, img.h)
        image = img
        if (n % 3 == 1) {
            val box = if (aligning) inset(Size(s.width, s.height)) else null
            hud.paint(img, s, hudRotation, _spots.value, box, if (box == null) overlay() else null, low, high)
        }
        if (_state.value.link != Link.LIVE) _state.update { it.copy(link = Link.LIVE, message = null) }
        if (n % 6 == 0) {
            val d = if (s.thermalDistance > 0) s.diopters() else overlay()?.takeIf { it.field != null }?.depth(0.5, 0.5) ?: s.diopters()
            val shown = if (d > 0.1) Math.round(10 / d) / 10f else null
            if (shown != _state.value.distance) _state.update { it.copy(distance = shown) }
        }
    }

    /** The current colour range, for locking it. */
    fun currentRange(): Pair<Float, Float>? = if (low.isNaN()) null else low to high

    // ---- Saved temperatures ----

    /** The newest picture as text: settings and spots first, then one line per row of pixels. Always Celsius. */
    fun csv(): String? {
        val img = image ?: return null
        val s = scene?.settings ?: return null
        return buildString {
            append("# degrees Celsius, ${img.w}x${img.h}, sensor orientation\n")
            append("# emissivity ${s.emissivity}, reflected ${s.reflectedC}\n")
            for (p in _spots.value) append("# spot ${p.id}: column ${p.x.toInt()}, row ${p.y.toInt()}, ${"%.2f".format(Locale.ROOT, img.at(p.x, p.y))}\n")
            for (y in 0 until img.h) (0 until img.w).joinTo(this, ",", postfix = "\n") { "%.2f".format(Locale.ROOT, img.celsius[y * img.w + it]) }
        }
    }

    companion object {
        private const val TAG = "UniCam.Thermal"
        private const val MIN_SPAN = 3f

        fun degrees(c: Float?, fahrenheit: Boolean): String = when {
            c == null || c < -200 -> "--"
            fahrenheit -> "%.1f°F".format(c * 1.8f + 32)
            else -> "%.1f°C".format(c)
        }
    }
}
