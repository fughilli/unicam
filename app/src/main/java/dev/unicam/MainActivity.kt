package dev.unicam

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.unicam.thermal.*
import dev.unicam.ui.CameraScreen
import dev.unicam.ui.PermissionScreen
import dev.unicam.ui.Viewer
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.resume
import android.util.Log

/** Progress of lining up the two cameras. */
data class Align(
    val points: List<AlignPoint> = emptyList(), val pose: ThermalPose? = null, val note: String? = null, val warning: Boolean = false,
)

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    val audio = AudioEngine(app)
    val thermal = Thermal(app)
    val camera = CameraEngine(app, audio, thermal)

    val lenses: List<Lens> by lazy { Lens.all(app.getSystemService(CameraManager::class.java)) }
    private val _settings = MutableStateFlow(store.load())
    val settings: StateFlow<Settings> = _settings
    val lens: Lens? get() = lensFor(_settings.value)
    fun lensFor(s: Settings) = lenses.firstOrNull { it.key == s.lensKey } ?: lenses.firstOrNull()

    private val _countdown = MutableStateFlow(0)
    val countdown: StateFlow<Int> = _countdown
    private var timer: Job? = null
    /** Clockwise degrees the device is turned from its natural orientation, in steps of 90. */
    private val _device = MutableStateFlow(0)
    /** Quarter turn the phone is held at, clockwise from upright. */
    val device: StateFlow<Int> = _device
    private val deviceDegrees get() = _device.value
    private var held = false
    /** With [hold], later sensor readings are ignored. Only for tests. */
    fun turnTo(degrees: Int, hold: Boolean = false) {
        if (held && !hold) return
        held = hold
        _device.value = degrees
        camera.setDevice(degrees)
    }

    fun update(change: (Settings) -> Settings) {
        val wanted = change(_settings.value)
        val l = lensFor(wanted) ?: return
        val fitted = l.fit(wanted)
        _settings.value = fitted
        store.save(fitted)
        audio.configure(fitted.micKey, fitted.audioSource, fitted.gainDb)
        camera.apply(fitted, l)
    }

    val clipStore = Clips(app)
    private val _clips = MutableStateFlow<List<Clip>>(emptyList())
    val clips: StateFlow<List<Clip>> = _clips
    private val _viewing = MutableStateFlow(false)
    val viewing: StateFlow<Boolean> = _viewing
    private var visible = false

    init {
        viewModelScope.launch { camera.state.map { it.lastClip }.distinctUntilChanged().collect { refreshClips() } }
    }

    private suspend fun refreshClips() { _clips.value = clipStore.list() }

    fun setVisible(on: Boolean) {
        visible = on
        if (on) viewModelScope.launch { refreshClips() }
        applyActive()
    }

    fun openViewer() {
        if (camera.state.value.rec != RecState.IDLE || _clips.value.isEmpty()) return
        _viewing.value = true
        applyActive()
    }

    fun closeViewer() {
        if (!_viewing.value) return
        _viewing.value = false
        applyActive()
    }

    fun deleteClip(clip: Clip) { viewModelScope.launch { clipStore.delete(clip.uri); refreshClips() } }

    /** Playback needs the mic released too: an open Bluetooth mic forces call-quality sound. */
    private fun applyActive() {
        val on = visible && !_viewing.value
        if (on) { listen(); update { it } } else { cancelTimer(); endAlign(false); audio.stop() }
        thermal.setActive(on)
        camera.setActive(on)
    }

    /** The mic is only open while there may be something to record. */
    private fun listen() { if (_settings.value.photoMode) audio.stop() else audio.start() }

    fun setPhotoMode(on: Boolean) {
        if (camera.state.value.rec != RecState.IDLE) return
        cancelTimer()
        update { it.copy(photoMode = on) }
        listen()
    }

    /** The big button, and the volume keys. */
    fun shutter() {
        if (!_settings.value.photoMode || camera.state.value.rec != RecState.IDLE) return toggleRecording()
        if (timer?.isActive == true) cancelTimer() else timer = viewModelScope.launch { countDown(); takePhoto() }
    }

    private suspend fun countDown() {
        for (n in _settings.value.timerSec downTo 1) { _countdown.value = n; delay(1000) }
        _countdown.value = 0
    }

    private fun toggleRecording() {
        when (camera.state.value.rec) {
            RecState.RECORDING, RecState.PAUSED -> camera.stopRecording()
            RecState.SAVING -> Unit
            RecState.IDLE -> if (timer?.isActive == true) cancelTimer() else timer = viewModelScope.launch {
                countDown()
                camera.startRecording(deviceDegrees)
            }
        }
    }

    // ---- Thermal ----

    private val _photo = MutableStateFlow<String?>(null)
    /** Outcome of the last photo, shown briefly. */
    val photoNote: StateFlow<String?> = _photo
    private val _shots = MutableStateFlow(0)
    /** Goes up with every photo, for the viewfinder to blink. */
    val shots: StateFlow<Int> = _shots
    fun clearPhotoNote() { _photo.value = null }

    fun takePhoto() {
        val csv = if (_settings.value.thermalCsv && camera.state.value.combined) thermal.csv() else null
        _shots.value++
        camera.takePhoto(deviceDegrees) { photo ->
            viewModelScope.launch {
                _photo.value = if (photo == null) "Could not take the photo" else runCatching { clipStore.savePhoto(photo, csv) }
                    .fold({ if (csv != null) "Photo and temperatures saved" else "Photo saved" }, { "Could not save the photo: ${it.message}" })
                refreshClips()
            }
        }
    }

    private val _align = MutableStateFlow<Align?>(null)
    val align: StateFlow<Align?> = _align
    private var measuring: Job? = null

    fun startAlign() {
        stopAuto()
        thermal.aligning = true
        _align.value = Align()
    }

    /** One tap on the hot object. [u], [v] are 0..1 in sensor orientation. */
    fun alignTap(u: Float, v: Float) {
        val now = _align.value ?: return
        if (measuring?.isActive == true) return
        // Both pictures are read at the moment of the tap, so a hand moving while the lens focuses does no harm.
        val blob = thermal.image?.hotBlob() ?: return
        val ray = thermal.ray(u.toDouble(), v.toDouble()) ?: return
        if (blob !is ThermalImage.Blob.Found) {
            _align.value = now.copy(note = (blob as ThermalImage.Blob.Problem).why, warning = true)
            return
        }
        val l = lens ?: return
        measuring = viewModelScope.launch {
            val fixed = _settings.value.thermalDistance
            var diopters: Float? = if (fixed > 0) 1 / fixed else null
            if (diopters == null) {
                _align.value = now.copy(note = "Focusing to measure the distance…")
                camera.focusAt(u to v)
                delay(500)
                val r = withTimeoutOrNull(3000) { camera.state.first { it.readout.focusLocked } }?.readout
                diopters = r?.focusDiopters
            }
            val a = _align.value ?: return@launch
            if (diopters == null) {
                _align.value = a.copy(note = "Could not focus there. Try again, or set the distance by hand.", warning = true)
                return@launch
            }
            solve(l, a.points + AlignPoint(ray.first, ray.second, blob.x, blob.y, diopters.toDouble()),
                "Added at ${if (diopters > 0.1f) "%.1f m".format(1 / diopters) else "a far distance"}.")
        }
    }

    fun undoAlign() { val l = lens ?: return; _align.value?.let { solve(l, it.points.dropLast(1), "Removed the last point.") } }

    /** Forgets everything about the current pose but its quarter turns. */
    private fun freshGuess(l: Lens) = thermal.pose(_settings.value, l)?.let { thermal.guess(l, it.turn) }

    private fun solve(l: Lens, points: List<AlignPoint>, note: String) {
        val pose = ThermalGeometry.solve(points, freshGuess(l) ?: return)
        _align.value = Align(points, pose.takeIf { points.isNotEmpty() }, note)
    }

    fun endAlign(keep: Boolean) {
        val a = _align.value ?: return
        measuring?.cancel()
        val l = lens
        if (keep && a.pose != null && l != null) update { thermal.savePose(it, l, a.pose) }
        _align.value = null
        thermal.aligning = false
        camera.focusAt(null)
    }

    // ---- Lining up automatically ----

    private val motion = Motion(app)
    private val _auto = MutableStateFlow<String?>(null)
    /** What automatic alignment is doing, while it runs or has something to say. */
    val auto: StateFlow<String?> = _auto
    private var autoJob: Job? = null

    /** Collects views while the phone is moved around, and saves a pose once separate halves of them agree on it. */
    fun startAuto() {
        stopAuto()
        val l = lens ?: return
        autoJob = viewModelScope.launch {
            try {
                motion.start(this@launch)
                motion.restart()
                val dump = AlignDump(getApplication())
                val views = ArrayList<AutoAlign.View>()
                var taken = 0
                _auto.value = "Lining up the pictures. Look around slowly and pause on things with clear outlines."
                while (taken < MAX_VIEWS) {
                    delay(100)
                    if (lens?.key != l.key) return@launch stopAuto()
                    if (!motion.fresh() || thermal.state.value.calibrating || camera.state.value.rec != RecState.IDLE) continue
                    val pair = withTimeoutOrNull(1000) { grabPair() } ?: continue
                    if (!motion.still()) continue
                    if (pair.luma.average() < 15) { _auto.value = "Too dark, or the camera is covered. ($taken views so far)"; continue }
                    // Up close, the two cameras look at different things.
                    if (pair.diopters > 1.6) { _auto.value = "Too close. Step back so that things are 1 to 3 m away. ($taken views so far)"; continue }
                    val view = withContext(Dispatchers.Default) { AutoAlign.View(pair) }
                    if (view.detail < MIN_DETAIL) continue
                    motion.keep()
                    views += view; taken++
                    withContext(Dispatchers.IO) { dump.add(pair) }
                    if (views.size > KEEP_VIEWS) views.removeAt(0)
                    _auto.value = if (taken < FIRST_SOLVE) "Lining up: view $taken of about $FIRST_SOLVE. Point somewhere else and pause."
                        else "Lining up: checking $taken views. Keep looking around."
                    if (taken < FIRST_SOLVE || taken % 2 != 0) continue
                    val guess = freshGuess(l) ?: return@launch stopAuto()
                    val r = withContext(Dispatchers.Default) { AutoAlign.solve(views.toList(), guess) }
                    Log.i("UniCam.Thermal", "align: $taken views, score %.3f, halves %.1f px apart, ${r.pose}".format(r.score, r.disagreement))
                    if (r.sure) {
                        update { thermal.savePose(it, l, r.pose) }
                        _auto.value = "Lined up from $taken views."
                        delay(4000)
                        _auto.value = null
                        return@launch
                    }
                }
                _auto.value = "Could not line up from these views. Try a scene with people, lamps, windows or appliances in it."
                delay(8000)
                _auto.value = null
            } finally { motion.stop(this@launch) }
        }
    }

    /** Keeps the overlay lined up at the scene's distance by comparing the two pictures, once they have been aligned. */
    private suspend fun trackDistance() {
        motion.start(this)
        try {
            while (true) {
                delay(250)
                val s = _settings.value; val l = lens ?: continue
                val pose = thermal.savedPose(s, l)?.takeIf { it.auto || it.byHand || it.points > 0 }
                if (pose == null || s.thermalDistance > 0 || s.thermalMode == ThermalMode.THERMAL || autoJob?.isActive == true ||
                    _adjust.value != null || _align.value != null) { thermal.distance.forgetMatch(); continue }
                if (thermal.state.value.calibrating || !motion.still()) continue
                val pair = withTimeoutOrNull(1000) { grabPair() } ?: continue
                val view = withContext(Dispatchers.Default) { AutoAlign.View(pair) }
                if (pair.field != null) thermal.distance.onOffset(withContext(Dispatchers.Default) { AutoAlign.offset(view, pose) }.also { Log.i("UniCam.Thermal", "laser offset $it") })
                else thermal.distance.onMatch(withContext(Dispatchers.Default) { AutoAlign.depth(view, pose, pair.diopters) })
            }
        } finally { motion.stop(this) }
    }
    private var tracking: Job? = null

    fun stopAuto() { autoJob?.cancel(); autoJob = null; _auto.value = null }

    private suspend fun grabPair(): ViewPair? = suspendCancellableCoroutine { c ->
        camera.grabLuma { luma, w, h -> if (c.isActive) c.resume(thermal.pair(luma, w, h)) }
    }

    private companion object {
        const val FIRST_SOLVE = 8
        const val KEEP_VIEWS = 14
        const val MAX_VIEWS = 30
        const val MIN_DETAIL = 0.03
    }

    // ---- Moving the overlay by hand ----

    /** The poses to go back to on cancel, while the overlay is being moved by hand. */
    private val _adjust = MutableStateFlow<Map<String, ThermalPose>?>(null)
    val adjust: StateFlow<Map<String, ThermalPose>?> = _adjust

    fun startAdjust() { stopAuto(); _adjust.value = _settings.value.thermalPoses }

    fun adjustBy(from: Pair<Float, Float>, to: Pair<Float, Float>, scale: Float, twist: Double) {
        val l = lens ?: return
        if (_adjust.value == null) return
        thermal.nudged(from, to, scale, twist)?.let { p -> update { thermal.savePose(it, l, p) } }
    }

    fun resetAdjust() {
        val l = lens ?: return
        freshGuess(l)?.let { p -> update { thermal.savePose(it, l, p) } }
    }

    fun endAdjust(keep: Boolean) {
        val before = _adjust.value ?: return
        if (!keep) update { it.copy(thermalPoses = before) }
        _adjust.value = null
    }

    /** Turns the thermal picture a quarter turn, which also discards the alignment made for the old one. */
    fun turnThermal() {
        val l = lens ?: return
        val turn = thermal.pose(_settings.value, l)?.turn ?: return
        thermal.guess(l, (turn + 1) % 4)?.let { p -> update { thermal.savePose(it, l, p) } }
    }

    // Runs at once, so it has to come after everything it uses has been set up.
    init {
        viewModelScope.launch {
            combine(thermal.state, _settings) { t, s -> t.link == Link.LIVE && s.thermalMode != ThermalMode.OFF }
                .distinctUntilChanged().collect { on -> if (!on) { stopAuto(); endAlign(false); endAdjust(true) }; camera.setThermal(on)
                    tracking?.cancel()
                    if (on) tracking = viewModelScope.launch { trackDistance() }
                    // Also redoes alignments from before the laser was used, which would now be off.
                    if (on && lens?.let { l -> thermal.savedPose(_settings.value, l).let { it == null || it.auto && !it.ranged && l.hasLaser } } == true) startAuto()
                }
        }
    }

    private fun cancelTimer() { timer?.cancel(); _countdown.value = 0 }

    override fun onCleared() { audio.stop(); thermal.setActive(false); camera.setActive(false) }
}

class MainActivity : ComponentActivity() {
    private val vm: CameraViewModel by viewModels()
    private val granted = MutableStateFlow(false)
    private var started = false
    private val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        testTurn(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(darkColorScheme(primary = Color(0xFFFFC857), onPrimary = Color.Black, surface = Color(0xFF141414))) {
                PermissionScreen(granted, needed, ::checkPermissions) {
                    val viewing by vm.viewing.collectAsStateWithLifecycle()
                    if (viewing) Viewer(vm) else CameraScreen(vm)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); testTurn(intent) }

    /** `am start … --ei turn 90` stands in for turning the phone, in debug builds. */
    private fun testTurn(i: Intent) {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && i.hasExtra("turn")) vm.turnTo(i.getIntExtra("turn", 0), hold = true)
    }

    override fun onStart() { super.onStart(); started = true; checkPermissions() }

    override fun onStop() {
        started = false
        if (granted.value) vm.setVisible(false)
        super.onStop()
    }

    private fun checkPermissions() {
        granted.value = needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (granted.value && started) vm.setVisible(true)
    }

    /** Volume keys act as the shutter, so a selfie stick or a Bluetooth remote works too. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (granted.value && !vm.viewing.value && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA)) {
            if (event.repeatCount == 0) vm.shutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
