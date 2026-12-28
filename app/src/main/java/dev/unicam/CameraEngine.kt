package dev.unicam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import dev.unicam.thermal.Thermal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class RecState { IDLE, RECORDING, PAUSED, SAVING }

data class Readout(
    val iso: Int? = null, val shutterNs: Long? = null, val focusDiopters: Float? = null, val focused: Boolean = false,
    /** Focus was asked for at a point and has settled there. */
    val focusLocked: Boolean = false,
    val kelvin: Int? = null, val activeLensId: String? = null, val lowLightBoost: Boolean = false,
)

data class CameraState(
    val ready: Boolean = false,
    val rec: RecState = RecState.IDLE,
    val previewSize: Size? = null,
    val sensorOrientation: Int = 90,
    val readout: Readout = Readout(),
    val lastClip: Uri? = null,
    val message: String? = null,
    /** The picture goes through the compositor, which adds the thermal camera's. */
    val combined: Boolean = false,
)

/** Owns the camera device, its session and the current recording. All of it runs on one thread. */
class CameraEngine(private val context: Context, private val audio: AudioEngine, private val thermal: Thermal) {
    private val cm = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = java.util.concurrent.Executor { handler.post(it) }

    private val _state = MutableStateFlow(CameraState())
    val state: StateFlow<CameraState> = _state
    private val _laser = MutableStateFlow<FloatArray?>(null)
    /** The laser rangefinder's zones in millimetres, while something uses them. */
    val laser: StateFlow<FloatArray?> = _laser

    private data class SessionKey(
        val photo: Boolean, val lens: String, val spec: VideoSpec, val stabilization: Stabilization, val surface: Surface, val combined: Boolean, val laser: Boolean,
    )

    private var active = false
    private var thermalOn = false
    private var displayDegrees = 0
    private var deviceDegrees = 0
    private var compositor: Compositor? = null
    private var surface: Surface? = null
    private var surfaceSize: Size? = null
    private var settings: Settings? = null
    private var lens: Lens? = null

    private var device: CameraDevice? = null
    private var opening: String? = null
    private var session: CameraCaptureSession? = null
    private var sessionKey: SessionKey? = null
    /** Bumped whenever a session is torn down, so late callbacks from an old one are ignored. */
    private var generation = 0
    private var recorder: ClipRecorder? = null
    /** Takes the place of [recorder] in photo mode. */
    private var stills: ImageReader? = null
    private var waiting: ((Photo?) -> Unit)? = null
    private var focusRegion: MeteringRectangle? = null
    private var sensorTransform: ColorSpaceTransform? = null
    private var lastReadout = 0L
    private var failures = 0

    // ---- Called from the UI ----

    fun setActive(on: Boolean) = post {
        active = on
        if (on) { failures = 0; reconcile() } else { stopNow(); closeDevice() }
    }

    /** Whether to combine the thermal picture in. Takes effect after the current recording. */
    fun setThermal(on: Boolean) = post { if (on != thermalOn) { thermalOn = on; failures = 0; reconcile() } }

    /** How far the screen's content is turned, as Surface.ROTATION_* in degrees. */
    fun setDisplay(degrees: Int) = post {
        displayDegrees = degrees
        if (_state.value.combined) {
            aim()
            settings?.let { s -> lens?.let { l -> _state.update { it.copy(previewSize = combinedPreview(l, s)) } } }
        }
    }

    /** How far the phone itself is turned, for labels in the picture. */
    fun setDevice(degrees: Int) = post { deviceDegrees = degrees; aim() }

    /** Clockwise turn that makes the sensor's picture upright on this screen. */
    private fun displayRotation(l: Lens) = VideoMath.recordingRotation(l.sensorOrientation, (360 - displayDegrees) % 360, l.front)

    private fun combinedPreview(l: Lens, s: Settings) = l.previewSize(Size(s.width, s.height)).let {
        if (displayRotation(l) % 180 != 0) Size(it.height, it.width) else it
    }

    private fun aim() {
        val l = lens ?: return
        compositor?.previewRotation = displayRotation(l)
        // While recording, labels stay upright for the clip.
        if (!recording()) thermal.hudRotation = VideoMath.recordingRotation(l.sensorOrientation, deviceDegrees, l.front)
    }

    /** Takes a photo in photo mode, or of the combined picture, which works during a recording too. */
    fun takePhoto(deviceDegrees: Int, save: (Photo?) -> Unit) = post {
        val l = lens ?: return@post save(null)
        val rotation = VideoMath.recordingRotation(l.sensorOrientation, deviceDegrees, l.front)
        compositor?.let { c ->
            return@post c.takePhoto(rotation) { b -> save(b?.let { Photo { out -> check(b.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "Could not encode the photo" } } }) }
        }
        val cs = session; val reader = stills
        if (cs == null || reader == null || waiting != null) return@post save(null)
        waiting = save
        val gen = generation
        attempt("Taking the photo") {
            val b = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(surface!!); b.addTarget(reader.surface)
            tune(l, b)
            b.set(CaptureRequest.JPEG_ORIENTATION, rotation)
            b.set(CaptureRequest.JPEG_QUALITY, 95)
            cs.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(cs: CameraCaptureSession, req: CaptureRequest, failure: CaptureFailure) { if (gen == generation) deliver(null) }
            }, handler)
        }.onFailure { deliver(null) }
    }

    private fun deliver(photo: Photo?) { waiting?.invoke(photo); waiting = null }

    fun grabLuma(done: (FloatArray, Int, Int) -> Unit) = post { compositor?.grabLuma(done) }

    fun setSurface(s: Surface?, size: Size?) = post {
        if (s == null || s != surface) { stopNow(); closeSession() }
        val resized = s != null && s == surface && size != surfaceSize
        surface = s
        surfaceSize = size
        // The graphics driver keeps drawing at the size it first saw, and Android drops such frames.
        if (resized && session != null) compositor?.setPreview(s)
        reconcile()
    }

    /** Ignored if another surface has already taken over. */
    fun dropSurface(s: Surface) = post {
        if (s == surface) { stopNow(); closeSession(); surface = null; surfaceSize = null }
    }

    fun apply(s: Settings, l: Lens) = post {
        if (l.key != lens?.key) focusRegion = null
        // Zoom and lens changes must reach the overlay together with the camera.
        thermal.configure(s, l)
        settings = s
        lens = l
        failures = 0
        recorder?.takeIf { recording() }?.setAudioDelay(s.delayFor(s.micKey))
        if (recording()) repeat(true) else reconcile()
    }

    /** [x], [y] are 0..1 in sensor orientation; null returns to continuous autofocus. */
    fun focusAt(point: Pair<Float, Float>?) = post {
        val l = lens ?: return@post
        focusRegion = point?.let { (x, y) ->
            val a = l.activeArray
            val video = settings?.let { l.frame(it, _state.value.combined) }?.let { it.width.toFloat() / it.height } ?: (16f / 9)
            // The picture uses the full width of the sensor and a centred band of its height.
            val h = minOf(a.height().toFloat(), a.width() / video)
            val cx = x * a.width()
            val cy = (a.height() - h) / 2 + y * h
            val half = a.width() / 20
            val r = Rect((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            if (r.intersect(0, 0, a.width() - 1, a.height() - 1)) MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1) else null
        }
        repeat(recording())
        if (focusRegion != null && settings?.manualFocus == false && CameraMetadata.CONTROL_AF_MODE_AUTO in l.afModes) {
            attempt("Focus") {
                session?.capture(request(recording(), CameraMetadata.CONTROL_AF_TRIGGER_START), captureCallback(generation), handler)
            }
        }
    }

    fun startRecording(deviceDegrees: Int) = post {
        val s = settings; val l = lens; val r = recorder
        if (_state.value.rec != RecState.IDLE || session == null || s == null || l == null || r == null) return@post
        try {
            r.start(VideoMath.recordingRotation(l.sensorOrientation, deviceDegrees, l.front), s.delayFor(s.micKey)) { result ->
                post { finished(r, result) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "start", e)
            fail("Could not start recording: ${e.message}")
            r.discard()
            recorder = null
            closeSession()
            reconcile()
            return@post
        }
        audio.sink = AudioEngine.Sink(r::onAudio)
        compositor?.let {
            thermal.hudRotation = VideoMath.recordingRotation(l.sensorOrientation, deviceDegrees, l.front)
            it.setRecord(r.inputSurface)
        }
        _state.update { it.copy(rec = RecState.RECORDING) }
        repeat(true)
    }

    fun togglePause() = post {
        val r = recorder ?: return@post
        when (_state.value.rec) {
            RecState.RECORDING -> { r.pause(); _state.update { it.copy(rec = RecState.PAUSED) } }
            RecState.PAUSED -> { r.resume(); _state.update { it.copy(rec = RecState.RECORDING) } }
            else -> Unit
        }
    }

    fun stopRecording() = post { stopNow() }

    /** Position in the current clip. Safe from any thread. */
    fun elapsedNs(): Long = clipTimeline?.elapsed(System.nanoTime()) ?: 0
    @Volatile private var clipTimeline: Timeline? = null

    fun clearMessage() = _state.update { it.copy(message = null) }

    // ---- Recording ----

    private fun recording() = _state.value.rec.let { it == RecState.RECORDING || it == RecState.PAUSED }

    private fun stopNow() {
        if (!recording()) return
        _state.update { it.copy(rec = RecState.SAVING) }
        repeat(false)
        compositor?.setRecord(null)
        recorder?.stop()
    }

    private fun finished(r: ClipRecorder, result: ClipRecorder.Result) {
        audio.sink = null
        clipTimeline = null
        if (recorder === r) recorder = null
        _state.update { it.copy(rec = RecState.IDLE, lastClip = result.uri ?: it.lastClip, message = result.error ?: it.message) }
        // An encoder is good for one clip, so the next one needs a session around a fresh encoder.
        closeSession()
        reconcile()
    }

    // ---- Device and session ----

    private fun reconcile() {
        if (_state.value.rec != RecState.IDLE) return // finished() comes back here
        val l = lens
        val combined = thermalOn
        val s = settings?.let { if (combined) it.forThermal() else if (it.photoMode) it.forPhoto() else it }
        if (!active || s == null || l == null) return
        val preview = if (combined) combinedPreview(l, s) else l.previewSize(l.frame(s, false))
        // The UI makes a new view for the other kind of picture; the old one's surface is about to go away.
        if (combined != _state.value.combined) { closeSession(); surface = null; surfaceSize = null }
        val target = surface
        _state.update { it.copy(previewSize = preview, sensorOrientation = l.sensorOrientation, combined = combined) }
        // The UI resizes the surface to previewSize and then calls setSurface again.
        if (target == null || !target.isValid) return closeSession()

        if (device?.id != l.cameraId) return open(l.cameraId)
        val spec = VideoSpec(s.codec, s.width, s.height, s.fps, s.effectiveBitrateMbps() * 1_000_000, s.hdr)
        val key = SessionKey(s.photoMode && !combined && l.photoSize != null, l.key, spec, s.stabilization, target, combined, laserWanted(l))
        // A combined session survives a resize, so turning the phone does not interrupt it.
        if (surfaceSize != preview && !(combined && key == sessionKey)) return closeSession()
        if (key != sessionKey) createSession(key, l, s) else if (session != null) repeat(false)
    }

    @SuppressLint("MissingPermission") // The engine is only activated once permission is granted.
    private fun open(id: String) {
        if (opening == id) return
        closeDevice()
        opening = id
        attempt("Opening the camera") {
            cm.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (opening != id || !active) { d.close(); return }
                    opening = null
                    device = d
                    reconcile()
                }

                override fun onDisconnected(d: CameraDevice) = lost(d, "Another app took over the camera")
                override fun onError(d: CameraDevice, error: Int) = lost(d, "Camera error $error")

                private fun lost(d: CameraDevice, why: String) {
                    Log.w(TAG, why)
                    if (opening == id) opening = null
                    if (device === d) { stopNow(); closeSession(); device = null }
                    d.close()
                    if (active) { fail(why); retryLater() }
                }
            })
        }.onFailure { opening = null; retryLater() }
    }

    private fun createSession(key: SessionKey, l: Lens, s: Settings) {
        closeSession()
        val gen = generation
        sessionKey = key
        attempt("Setting up ${s.width}x${s.height} at ${s.fps} fps") {
            val r = if (key.photo) null else ClipRecorder(context, key.spec).also { recorder = it }
            val still = if (key.photo) ImageReader.newInstance(l.photoSize!!.width, l.photoSize.height, ImageFormat.JPEG, 2).also { stills = it } else null
            still?.setOnImageAvailableListener({ reader ->
                val bytes = reader.acquireNextImage()?.use { i -> i.planes[0].buffer.let { b -> ByteArray(b.remaining()).also(b::get) } }
                deliver(bytes?.let { Photo { out -> out.write(it) } })
            }, handler)
            val mixer = if (key.combined) Compositor(Size(s.width, s.height), thermal) { post { fail(it) } } else null
            compositor = mixer
            aim()
            val outputs = (if (mixer != null) listOf(mixer.input to false) else listOf(key.surface to true, (still?.surface ?: r!!.inputSurface) to false)).map { (target, isPreview) ->
                OutputConfiguration(target).apply {
                    l.physicalId?.let(::setPhysicalCameraId)
                    if (s.hdr) dynamicRangeProfile = DynamicRangeProfiles.HLG10
                    // Same clock as AudioRecord, which is what keeps sound and picture together.
                    if (!isPreview && still == null) timestampBase = OutputConfiguration.TIMESTAMP_BASE_MONOTONIC
                    val use = if (isPreview) CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW
                        else if (still != null) CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE
                        else CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD
                    if (mixer == null && l.hasUseCase(use.toLong())) streamUseCase = use.toLong()
                }
            }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(cs: CameraCaptureSession) {
                        if (gen != generation) return cs.close()
                        session = cs
                        failures = 0
                        repeat(false)
                        // Only now has the camera let go of the preview, if it was drawing there itself.
                        mixer?.setPreview(key.surface)
                        _state.update { it.copy(ready = true) }
                    }

                    override fun onConfigureFailed(cs: CameraCaptureSession) {
                        if (gen != generation) return
                        if (key.laser && laserOk) { laserOk = false; sessionKey = null; return reconcile() }
                        // Keep sessionKey, so this combination is not retried until a setting changes.
                        fail(if (key.photo) "This camera cannot take photos with these settings." else "This camera cannot combine ${s.width}x${s.height}, ${s.fps} fps" +
                            (if (s.hdr) ", HDR" else "") + " and ${s.stabilization.label.lowercase()} stabilization. Change one of them.")
                    }
                })
            config.sessionParameters = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).also { b ->
                (if (key.photo) l.photoFps else l.fpsRange(s.fps))?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                Tuning(l, b).stabilization(s)
                if (key.laser) laser(l, b)
            }.build()
            device!!.createCaptureSession(config)
        }
    }

    private fun request(toRecorder: Boolean, afTrigger: Int? = null): CaptureRequest {
        val l = lens!!
        val b = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        val mixer = compositor
        if (mixer != null) b.addTarget(mixer.input) else {
            b.addTarget(surface!!)
            if (toRecorder) b.addTarget(recorder!!.inputSurface)
        }
        tune(l, b)
        if (laserWanted(l)) laser(l, b)
        afTrigger?.let { b.set(CaptureRequest.CONTROL_AF_TRIGGER, it) }
        return b.build()
    }

    private fun tune(l: Lens, b: CaptureRequest.Builder) {
        val s = settings!!
        Tuning(l, b).apply(if (compositor != null) s.forThermal() else if (s.photoMode) s.forPhoto() else s, focusRegion, sensorTransform)
        if (stills != null && s.exposure != Exposure.MANUAL) l.photoFps?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
    }

    private fun laserWanted(l: Lens) = laserOk && l.has(LASER_ON) && (thermalOn || settings?.depthMap == true)

    /** Pixel's undocumented switch for the laser rangefinder's readings. Off for good if a session ever fails with it. */
    private fun laser(l: Lens, b: CaptureRequest.Builder) {
        runCatching { b.set(CaptureRequest.Key(LASER_ON, ByteArray::class.java), byteArrayOf(1)) }
            .onFailure { laserOk = false; Log.w(TAG, "laser", it) }
    }
    private var laserOk = true
    private var lastRange = 0L

    private fun zones(result: TotalCaptureResult): FloatArray? =
        if (lens?.let(::laserWanted) != true) null
        else runCatching { result.get(CaptureResult.Key(LASER_ZONES, FloatArray::class.java)) }.getOrNull()

    private fun logRange(result: TotalCaptureResult) {
        val now = System.nanoTime()
        if (now - lastRange < 1_000_000_000) return
        lastRange = now
        val found = result.keys.filter { k -> RANGE_KEYS.any { it in k.name } }.map { k ->
            val v = runCatching { result.get(k) }.getOrNull()
            k.name.substringAfterLast('.') + "=" + when (v) { is FloatArray -> v.joinToString(prefix = "[", postfix = "]"); is ByteArray -> v.joinToString(prefix = "[", postfix = "]"); is IntArray -> v.joinToString(prefix = "[", postfix = "]"); else -> "$v" }
        }
        Log.i(TAG, "range: focus=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} shown=${thermal.state.value.distance} source='${thermal.state.value.source}' $found")
    }

    private fun repeat(toRecorder: Boolean) {
        val cs = session ?: return
        if (toRecorder) clipTimeline = recorder?.timeline
        attempt("Camera settings") { cs.setRepeatingRequest(request(toRecorder), captureCallback(generation), handler) }
    }

    private fun captureCallback(gen: Int) = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(cs: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
            if (gen != generation) return
            // Remembered from auto white balance, as the starting point for manual gains.
            if (result.get(CaptureResult.CONTROL_AWB_MODE) != CameraMetadata.CONTROL_AWB_MODE_OFF)
                sensorTransform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            val seen = zones(result)
            if (_laser.value?.contentEquals(seen ?: FloatArray(0)) != true) _laser.value = seen
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { thermal.onFocus(it, seen) }
            if (_state.value.combined || seen != null) logRange(result)
            val now = System.nanoTime()
            if (now - lastReadout < 200_000_000) return
            lastReadout = now
            val af = result.get(CaptureResult.CONTROL_AF_STATE)
            val readout = Readout(
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                shutterNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                focused = af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED,
                focusLocked = af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED,
                kelvin = result.get(CaptureResult.COLOR_CORRECTION_COLOR_TEMPERATURE)?.takeIf { it > 0 },
                activeLensId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID),
                lowLightBoost = result.get(CaptureResult.CONTROL_LOW_LIGHT_BOOST_STATE) == CameraMetadata.CONTROL_LOW_LIGHT_BOOST_STATE_ACTIVE,
            )
            val orientation = lens?.sensorOrientation ?: 90
            _state.update { it.copy(readout = readout, sensorOrientation = orientation) }
        }
    }

    private fun closeSession() {
        generation++
        sessionKey = null
        session?.let { runCatching { it.close() } }
        session = null
        compositor?.release()
        compositor = null
        deliver(null)
        _laser.value = null
        stills?.close(); stills = null
        // A recorder that is still saving frees itself when done.
        if (_state.value.rec == RecState.IDLE) { recorder?.discard(); recorder = null }
        _state.update { it.copy(ready = false) }
    }

    private fun closeDevice() {
        closeSession()
        opening = null
        device?.close()
        device = null
    }

    private fun retryLater() {
        if (failures++ < 5) handler.postDelayed({ reconcile() }, 1000)
    }

    private fun fail(message: String) = _state.update { it.copy(message = message) }

    private fun attempt(what: String, block: () -> Unit) = runCatching(block).onFailure {
        Log.e(TAG, what, it)
        fail("$what failed: ${it.message ?: it.javaClass.simpleName}")
    }

    private fun post(block: () -> Unit) { handler.post(block) }

    companion object {
        private const val TAG = "UniCam.Camera"
        const val LASER_ON = "com.google.pixel.experimental2023.rangingDistanceEnabled"
        private const val LASER_ZONES = "com.google.pixel.experimental2023.rangingDistance"
        private val RANGE_KEYS = listOf("rangingDistance", "afTof", "afObjectDistance")
    }
}
