package dev.miccam

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import kotlin.math.abs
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
)

/** A measuring point, in thermal pixels so that it stays on the heat it reads. */
data class Spot(val id: Int, val x: Double, val y: Double)

/** Runs the USB thermal module and turns its frames into what the screen, video and photos show. */
class Thermal(private val context: Context) {
    private val usb = context.getSystemService(UsbManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(ThermalState())
    val state: StateFlow<ThermalState> = _state
    private val _spots = MutableStateFlow<List<Spot>>(emptyList())
    val spots: StateFlow<List<Spot>> = _spots
    private var nextSpot = 1

    private var active = false
    private var reader: Reader? = null
    /** Kept after stopping, so that a quick restart waits for it to let go of the device. */
    private var retired: Reader? = null
    private val refused = mutableSetOf<String>()

    /** The newest picture, corrected for emissivity. */
    @Volatile var image: ThermalImage? = null
        private set

    private class Scene(val settings: Settings, val lens: Lens)
    @Volatile private var scene: Scene? = null
    @Volatile private var liveDiopters = 0f
    /** While lining the cameras up, the plain camera picture shows with the thermal one inset. */
    @Volatile var aligning = false
    /** Clockwise turn from the sensor image to upright labels. */
    @Volatile var hudRotation = 90

    // ---- Connection (main thread) ----

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> { d?.let { refused -= it.deviceName }; connect() }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (d?.let(::isModule) == true) drop(null)
                PERMISSION -> {
                    // Remembered so that saying no does not bring the question straight back.
                    if (d != null && !usb.hasPermission(d)) { refused += d.deviceName; drop("The thermal camera needs USB permission. Tap Connect to allow it.") }
                    else connect()
                }
            }
        }
    }

    fun setActive(on: Boolean) {
        if (on == active) return
        active = on
        if (on) {
            ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED); addAction(PERMISSION)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            connect()
        } else {
            context.unregisterReceiver(receiver)
            drop(null)
        }
    }

    fun retry() { refused.clear(); connect() }

    private fun isModule(d: UsbDevice) = d.vendorId == Ix1Protocol.VENDOR && d.productId == Ix1Protocol.PRODUCT

    private fun connect() {
        if (!active || reader != null) return
        val d = usb.deviceList.values.firstOrNull(::isModule) ?: return
        if (!usb.hasPermission(d)) {
            if (d.deviceName in refused) return
            val ask = Intent(PERMISSION).setPackage(context.packageName)
            // Mutable, because Android adds the answer to it.
            usb.requestPermission(d, PendingIntent.getBroadcast(context, 0, ask, PendingIntent.FLAG_MUTABLE))
            return
        }
        _state.value = ThermalState(Link.STARTING)
        reader = Reader(d, retired).also { it.start() }
        retired = null
    }

    private fun drop(message: String?) {
        reader?.alive = false
        reader?.interrupt()
        reader?.let { retired = it }
        reader = null
        image = null
        _state.value = ThermalState(message = message)
    }

    private inner class Reader(private val device: UsbDevice, private var previous: Reader?) : Thread("thermal") {
        @Volatile var alive = true
        @Volatile var wanted = false
        private var ix1: Ix1? = null

        override fun run() {
            var shutter: Thread? = null
            try {
                previous?.join(5000)
                previous = null
                if (!alive) return
                val cam = Ix1(usb, device).also { ix1 = it }
                var frames = 0
                while (alive) {
                    val raw = cam.readFrame()
                    if (!alive) break
                    if (frames++ == 0) {
                        Log.i(TAG, "streaming")
                        shutter = Thread({ keepCalibrated(cam) }, "thermal-shutter").apply { start() }
                    }
                    onFrame(raw, frames)
                }
            } catch (e: Exception) {
                Log.w(TAG, "thermal camera", e)
                if (alive) main.post {
                    if (reader === this) {
                        drop(e.message)
                        // Covers a hiccup; if it was unplugged there is nothing to find.
                        main.postDelayed({ connect() }, 1500)
                    }
                }
            } finally {
                alive = false
                shutter?.interrupt()
                runCatching { shutter?.join(3500) }
                ix1?.close()
            }
        }

        /** The module never calibrates itself, and drifts by several degrees while it warms up. */
        private fun keepCalibrated(cam: Ix1) {
            val start = System.nanoTime()
            var next = 0
            try {
                while (alive) {
                    val age = (System.nanoTime() - start) / 1e9
                    val due = age >= (WARM_UP.getOrNull(next) ?: (WARM_UP.last() + (next - WARM_UP.size + 1) * STEADY_SEC))
                    if (due) next++
                    if (wanted || due && scene?.settings?.thermalAutoCalibrate != false) {
                        wanted = false
                        _state.update { it.copy(calibrating = true) }
                        try { cam.calibrate() } finally { _state.update { it.copy(calibrating = false) } }
                    }
                    sleep(100)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) { Log.w(TAG, "calibrate", e) }
        }
    }

    fun calibrate() { reader?.wanted = true }

    // ---- Geometry ----

    fun configure(s: Settings, l: Lens) { scene = Scene(s, l) }

    /** Distance from the laser if it has one, else the lens position; 1/metres. */
    @Volatile private var focus = 0f
    @Volatile private var zones: FloatArray? = null
    /** Distance over the picture, smoothed; null while the laser sees too little. */
    @Volatile var field: ZoneField? = null
        private set
    /** Added to all of [field], in 1/metres: makes up for small errors in the alignment and the laser. */
    @Volatile private var offset = 0f
    @Volatile private var wantedOffset = 0f
    fun onOffset(found: Double?) { if (found != null) wantedOffset += (found.toFloat() - wantedOffset) * 0.5f }

    private class Match(val diopters: Float, val focus: Float, val at: Long)
    @Volatile private var match: Match? = null

    /** Called for every camera frame, so the overlay glides rather than jumps to a new distance. */
    fun onFocus(lens: Float, laser: FloatArray?) {
        val ranged = laser?.let(ThermalGeometry::middleDistance)
        zones = laser?.takeIf { ranged != null }
        val diopters = ranged?.let { 1000 / it } ?: lens
        focus = diopters
        val seen = laser?.let(ZoneField::of)
        field = seen?.let { field?.towards(it) ?: it }
        offset += (wantedOffset - offset) * 0.1f
        // A distance measured from the pictures beats the lens position, until the camera refocuses or it gets old.
        val m = match?.takeIf { System.nanoTime() - it.at < 3_000_000_000 && abs(it.focus - diopters) < 0.15f + 0.2f * diopters }
        liveDiopters += ((m?.diopters ?: diopters) - liveDiopters) * 0.2f
        val source = if (seen != null) "measured by the laser, separately for each part of the picture" else if (m != null) "measured from the two pictures" else if (ranged != null) "measured by the laser" else "from the camera's focus"
        if (_state.value.source != source) _state.update { it.copy(source = source) }
    }

    /** The laser's or else the focus's distance, in 1/metres. */
    val focusDiopters get() = focus.toDouble()
    fun onMatch(diopters: Double?) { if (diopters == null) return; match = Match(diopters.toFloat(), focus, System.nanoTime()) }
    fun forgetMatch() { match = null; wantedOffset = 0f }

    private fun Settings.diopters() = if (thermalDistance > 0) 1.0 / thermalDistance else liveDiopters.toDouble()

    private fun rays(sc: Scene) = sc.lens.intrinsics(sc.settings.width.toDouble() / sc.settings.height, sc.settings.zoom.toDouble()).inverse()

    /** Both pictures as they are now, for lining them up. */
    fun pair(luma: FloatArray, w: Int, h: Int): ViewPair? {
        val sc = scene ?: return null
        return ViewPair(luma, w, h, (image ?: return null).celsius, focus.toDouble(), rays(sc), zones, field)
    }

    /** Direction in front of the phone camera for a point in its picture. */
    fun ray(u: Double, v: Double): Pair<Double, Double>? = scene?.let { rays(it).map(u, v) }

    /** The current pose after the overlay is moved from one place in the picture to another (0..1, sensor orientation). */
    fun nudged(from: Pair<Float, Float>, to: Pair<Float, Float>, scale: Float, twist: Double): ThermalPose? {
        val sc = scene ?: return null
        val a = ray(from.first.toDouble(), from.second.toDouble()) ?: return null
        val b = ray(to.first.toDouble(), to.second.toDouble()) ?: return null
        return ThermalGeometry.nudge(pose(sc.settings, sc.lens), overlay()?.depth(from.first.toDouble(), from.second.toDouble()) ?: sc.settings.diopters(), a, b, scale.toDouble(), twist)
    }

    fun pose(s: Settings, l: Lens): ThermalPose = s.thermalPoses[l.key] ?: ThermalGeometry.guess(l.sensorOrientation, 0)

    /** From the phone camera's picture to thermal pixels, as currently shown. */
    fun overlay(): Overlay? {
        val sc = scene ?: return null
        val s = sc.settings
        val pose = pose(s, sc.lens)
        val rays = rays(sc)
        if (s.thermalMode == ThermalMode.THERMAL)
            return Overlay(ThermalGeometry.fit(s.width.toDouble() / s.height, pose.turn, s.zoom.toDouble()), DoubleArray(3), rays, null, 0.0)
        val grid = field?.takeIf { s.thermalDistance <= 0f }
        return Overlay(ThermalGeometry.rayToThermal(pose, 0.0) * rays, ThermalGeometry.shift(pose), rays, grid, if (grid != null) offset.toDouble() else s.diopters())
    }

    val opacity get() = scene?.settings?.thermalOpacity ?: 1f
    val mode get() = scene?.settings?.thermalMode ?: ThermalMode.OFF
    val palette get() = scene?.settings?.palette ?: Palette.IRON

    /** The alignment inset: its place in the upright picture (left, top, right, bottom), and that picture to thermal pixels. */
    fun inset(frame: Size): Pair<RectF, Mat3>? {
        val sc = scene ?: return null
        val turn = pose(sc.settings, sc.lens).turn
        val rot = hudRotation
        fun at(x: Double, y: Double): Pair<Double, Double> {
            val (u, v) = VideoMath.uprightToSensor(x.toFloat(), y.toFloat(), rot)
            val (tu, tv) = VideoMath.turned(u, v, turn)
            return tu.toDouble() * ThermalGeometry.W to tv.toDouble() * ThermalGeometry.H
        }
        val upright = if (rot % 180 != 0) Size(frame.height, frame.width) else frame
        val tall = (rot / 90 + turn) % 2 != 0
        val w = if (tall) 0.36f else 0.48f
        val h = w * upright.width / upright.height * if (tall) 4f / 3 else 3f / 4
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
        return _spots.value.minByOrNull { hypot(it.x - x, it.y - y) }?.takeIf { hypot(it.x - x, it.y - y) < 9 }?.id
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

    /** Palette positions of the newest picture; [version] changes with each one. */
    @Volatile var shades: ByteArray? = null
        private set
    @Volatile var version = 0
        private set

    private fun onFrame(raw: ShortArray, n: Int) {
        val s = scene?.settings ?: return
        val key = s.emissivity to s.reflectedC
        if (key != tableKey) { table = Heat.table(s.emissivity, s.reflectedC); tableKey = key }
        val img = ThermalImage(FloatArray(raw.size) { table[raw[it].toInt() and 0xffff] }, ThermalGeometry.W, ThermalGeometry.H)
        if (s.thermalLock) { low = s.thermalLow; high = s.thermalHigh } else {
            var (lo, hi) = img.range()
            // A flat scene would otherwise be stretched into pure noise.
            if (hi - lo < MIN_SPAN) { val mid = (lo + hi) / 2; lo = mid - MIN_SPAN / 2; hi = mid + MIN_SPAN / 2 }
            low = if (low.isNaN()) lo else low + (lo - low) * 0.15f
            high = if (high.isNaN()) hi else high + (hi - high) * 0.15f
        }
        val scale = 255 / (high - low).coerceAtLeast(0.1f)
        shades = ByteArray(raw.size) { ((img.celsius[it] - low) * scale).coerceIn(0f, 255f).toInt().toByte() }
        image = img
        version++
        if (n % 3 == 1) paintHud(img, s)
        if (_state.value.link != Link.LIVE) _state.update { it.copy(link = Link.LIVE, message = null) }
        if (n % 6 == 0) {
            val d = if (s.thermalDistance > 0) s.diopters() else overlay()?.takeIf { it.field != null }?.depth(0.5, 0.5) ?: s.diopters()
            val shown = if (d > 0.1) Math.round(10 / d) / 10f else null
            if (shown != _state.value.distance) _state.update { it.copy(distance = shown) }
        }
    }

    /** The current colour range, for locking it. */
    fun currentRange(): Pair<Float, Float>? = if (low.isNaN()) null else low to high

    // ---- Labels, drawn into the picture so that video and photos carry them ----

    private var front: Bitmap? = null
    private var back: Bitmap? = null
    private val hudLock = Any()
    @Volatile var hudVersion = 0
        private set
    var hudFrontRotation = 90
        private set

    /** Runs [use] with the newest labels, which stay unchanged meanwhile. */
    fun withHud(use: (Bitmap, rotation: Int) -> Unit) = synchronized(hudLock) { front?.let { use(it, hudFrontRotation) } }

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun paintHud(img: ThermalImage, s: Settings) {
        val rot = hudRotation
        val long = 1080 * maxOf(s.width, s.height) / minOf(s.width, s.height)
        val w = if (rot % 180 != 0) 1080 else long
        val h = if (rot % 180 != 0) long else 1080
        val b = back?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(0, PorterDuff.Mode.CLEAR)
        val box = if (aligning) inset(Size(s.width, s.height)) else null
        // Thermal pixels to label pixels, by way of the camera picture or the inset.
        val inInset = box?.second?.inverse()
        val shown = if (box == null) overlay() else null
        fun place(x: Double, y: Double): Pair<Float, Float>? {
            val (a, d) = (if (inInset != null) inInset.map(x, y) else shown?.unmap(x, y)) ?: return null
            val (px, py) = if (box != null) a.toFloat() to d.toFloat() else VideoMath.sensorToUpright(a.toFloat(), d.toFloat(), rot)
            return if (px in 0f..1f && py in 0f..1f) px * w to py * h else null
        }
        if (box != null) {
            shape.style = Paint.Style.STROKE; shape.strokeWidth = 4f; shape.color = Color.WHITE
            c.drawRect(box.first.left * w, box.first.top * h, box.first.right * w, box.first.bottom * h, shape)
            (img.hotBlob() as? ThermalImage.Blob.Found)?.let { f -> place(f.x, f.y)?.let { marker(c, it, 0xFF7CE38B.toInt(), null) } }
        } else if (s.thermalMode != ThermalMode.OFF) {
            if (s.showExtremes) for ((i, color) in listOf(img.cold to 0xFF7FC8FF.toInt(), img.hot to 0xFFFF6B5E.toInt()))
                place(i % img.w + 0.5, i / img.w + 0.5)?.let { marker(c, it, color, degrees(img.celsius[i], s.fahrenheit)) }
            for (p in _spots.value) place(p.x, p.y)?.let { marker(c, it, Color.WHITE, "${p.id}  ${degrees(img.at(p.x, p.y), s.fahrenheit)}") }
            scaleBar(c, w, h, s)
        }
        synchronized(hudLock) { back = front; front = b; hudFrontRotation = rot; hudVersion++ }
    }

    private fun marker(c: Canvas, at: Pair<Float, Float>, color: Int, label: String?) {
        val (x, y) = at
        for ((ink, width) in listOf(0xB0000000.toInt() to 9f, color to 4f)) {
            shape.style = Paint.Style.STROKE; shape.color = ink; shape.strokeWidth = width
            c.drawLine(x - 26, y, x - 8, y, shape); c.drawLine(x + 8, y, x + 26, y, shape)
            c.drawLine(x, y - 26, x, y - 8, shape); c.drawLine(x, y + 8, x, y + 26, shape)
        }
        if (label == null) return
        text.textSize = 38f
        val tw = text.measureText(label)
        // Keep the label on the picture near its edges.
        val left = if (x + 34 + tw + 20 > c.width) x - 34 - tw - 20 else x + 34
        val top = (y - 28).coerceIn(4f, c.height - 60f)
        tag(c, label, left, top, tw, color)
    }

    private fun tag(c: Canvas, label: String, left: Float, top: Float, tw: Float, color: Int) {
        shape.style = Paint.Style.FILL; shape.color = 0xA0000000.toInt()
        c.drawRoundRect(left, top, left + tw + 20, top + 54, 12f, 12f, shape)
        text.color = color
        c.drawText(label, left + 10, top + 41, text)
    }

    private fun scaleBar(c: Canvas, w: Int, h: Int, s: Settings) {
        val bar = RectF(w - 44f, h * 0.36f, w - 20f, h * 0.64f)
        shape.style = Paint.Style.FILL; shape.color = Color.BLACK
        c.drawRect(bar.left - 3, bar.top - 3, bar.right + 3, bar.bottom + 3, shape)
        shape.shader = LinearGradient(0f, bar.bottom, 0f, bar.top, s.palette.colors, null, Shader.TileMode.CLAMP)
        c.drawRect(bar, shape)
        shape.shader = null
        text.textSize = 34f
        for ((t, top) in listOf(high to bar.top - 64, low to bar.bottom + 10)) {
            val label = degrees(t, s.fahrenheit)
            val tw = text.measureText(label)
            tag(c, label, w - 16 - tw - 20, top, tw, Color.WHITE)
        }
    }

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
        private const val TAG = "MicCam.Thermal"
        private const val PERMISSION = "dev.miccam.USB_PERMISSION"
        private const val MIN_SPAN = 3f
        /** Seconds after starting. Drift is fastest at first. */
        private val WARM_UP = intArrayOf(1, 10, 30, 60, 120, 180)
        private const val STEADY_SEC = 120

        fun degrees(c: Float?, fahrenheit: Boolean): String = when {
            c == null || c < -200 -> "--"
            fahrenheit -> "%.1f°F".format(c * 1.8f + 32)
            else -> "%.1f°C".format(c)
        }
    }
}
