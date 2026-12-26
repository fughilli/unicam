package dev.unicam

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.pow

data class Mic(val key: String, val name: String, val kind: String, val detail: String, val bluetooth: Boolean)

data class AudioState(
    val mics: List<Mic> = emptyList(),
    /** What Android says is really feeding us, which can differ from what was asked for. */
    val activeName: String? = null,
    val status: String? = null,
    val warning: Boolean = false,
    val stereo: Boolean = false,
)

enum class Clipping { NONE, GAIN, MIC }

data class Levels(
    val left: Float = 0f, val right: Float = 0f,
    /** Held for a moment after each clip so that short peaks are visible. */
    val clipping: Clipping = Clipping.NONE,
    /** Whether anything has clipped since this recording started. */
    val clippedInTake: Boolean = false,
)

/**
 * Captures from the chosen input for as long as the app is visible, so levels show before recording starts.
 * Always outputs 48 kHz stereo 16-bit, which lets the mic change mid-recording.
 */
class AudioEngine(context: Context) {
    /** Called on the capture thread with interleaved samples and the monotonic time of the first one. */
    fun interface Sink { fun onAudio(samples: ShortArray, timeNs: Long) }

    private val am = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(AudioState())
    val state: StateFlow<AudioState> = _state
    private val _levels = MutableStateFlow(Levels())
    val levels: StateFlow<Levels> = _levels

    @Volatile var sink: Sink? = null
        set(value) { if (value != null) clippedInTake = false; field = value }
    @Volatile private var clippedInTake = false
    @Volatile private var gain = 1f

    // Everything below is touched on the main thread only.
    private var worker: Worker? = null
    /** Kept after stopping, so that a quick restart waits for it to let go of the Bluetooth route. */
    private var retired: Worker? = null
    private var running = false
    private var wantedKey: String? = null
    private var wantedSource: Int? = null
    private var openKey: Triple<Int?, Int?, String?>? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
    }

    fun start() {
        if (running) return
        running = true
        am.registerAudioDeviceCallback(deviceCallback, main)
        refresh()
    }

    fun stop() {
        if (!running) return
        running = false
        am.unregisterAudioDeviceCallback(deviceCallback)
        worker?.let { it.quit(); retired = it }
        worker = null
        openKey = null
        _levels.value = Levels()
        _state.update { it.copy(activeName = null, status = null, warning = false) }
    }

    fun configure(micKey: String?, source: Int?, gainDb: Float) {
        gain = 10f.pow(gainDb / 20)
        if (micKey == wantedKey && source == wantedSource) return
        wantedKey = micKey
        wantedSource = source
        if (running) refresh()
    }

    /** Starts the current mic afresh, for when a Bluetooth headset refused the first time. */
    fun retry() {
        openKey = null
        refresh()
    }

    private fun refresh() {
        if (!running) return
        val devices = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type in KINDS }
        _state.update { it.copy(mics = devices.map(::describe).distinctBy(Mic::key)) }
        val wanted = wantedKey?.let { key -> devices.firstOrNull { describe(it).key == key } }
        val missing = if (wantedKey != null && wanted == null) wantedKey else null

        val key = Triple(wanted?.id, wantedSource, missing)
        if (key == openKey) return
        openKey = key
        val previous = worker ?: retired
        retired = null
        previous?.quit()
        worker = Worker(wanted, wantedSource, missing?.substringBefore('|'), previous).also { it.start() }
    }

    private fun describe(d: AudioDeviceInfo): Mic {
        val kind = KINDS[d.type] ?: "Input"
        val builtIn = d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        val name = if (builtIn) "Phone mic" + d.address.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty() else d.productName.toString()
        val rates = d.sampleRates.maxOrNull()?.let { "up to ${it / 1000} kHz" }
        val channels = d.channelCounts.maxOrNull()?.let { if (it >= 2) "stereo" else "mono" }
        // The address tells apart two mics of the same model, and unlike the id it survives a reconnect.
        return Mic(
            key = "$name|${d.type}|${d.address}", name = name, kind = kind,
            detail = listOfNotNull(kind, channels, rates).joinToString(" · "),
            bluetooth = d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || d.type == AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
    }

    private inner class Worker(
        val device: AudioDeviceInfo?, val source: Int?, val missingName: String?, private var previous: Worker?,
    ) : Thread("mic") {
        @Volatile private var alive = true
        private var tookCommunicationRoute = false
        private var relinks = 0
        private var relink = false
        /** Bluetooth reports the route before sound flows; until the link is up every sample is exactly zero. */
        private var heard = false

        fun quit() { alive = false; interrupt() }

        private fun report(active: String?, status: String?, warning: Boolean, stereo: Boolean = false) {
            if (alive) _state.update { it.copy(activeName = active, status = status, warning = warning, stereo = stereo) }
        }

        override fun run() {
            // Two workers must never fight over the Bluetooth route.
            previous?.let { p -> while (p.isAlive) runCatching { p.join() } }
            previous = null
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                while (alive) {
                    try {
                        capture()
                    } catch (e: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "capture failed, retrying", e)
                        report(null, "Microphone unavailable: ${e.message}", true)
                        try { sleep(700) } catch (_: InterruptedException) { break }
                    }
                }
            } finally {
                releaseCommunicationRoute()
            }
        }

        private fun releaseCommunicationRoute() {
            if (!tookCommunicationRoute) return
            am.clearCommunicationDevice()
            am.mode = AudioManager.MODE_NORMAL
            tookCommunicationRoute = false
        }

        /** Opens the two-way link that Bluetooth headsets need before their mic carries any sound. */
        private fun takeCommunicationRoute(d: AudioDeviceInfo): Boolean {
            val target = am.availableCommunicationDevices.let { all ->
                all.firstOrNull { it.type == d.type && it.address == d.address } ?: all.firstOrNull { it.type == d.type }
            } ?: return false
            report(null, "Connecting to ${d.productName}…", false)
            tookCommunicationRoute = true
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (!am.setCommunicationDevice(target)) return false
            repeat(40) {
                if (am.communicationDevice?.id == target.id) return true
                sleep(100)
            }
            return false
        }

        @SuppressLint("MissingPermission") // The app only starts this engine once permission is granted.
        private fun open(stereo: Boolean): AudioRecord {
            val mask = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val min = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_FLOAT)
            val src = source ?: if (device == null || device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
                MediaRecorder.AudioSource.CAMCORDER else MediaRecorder.AudioSource.MIC
            return AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(maxOf(min * 4, RATE / 2 * 4 * (if (stereo) 2 else 1)))
                .build()
        }

        private fun capture() {
            if (relink) {
                // Android only asks the headset again after the old request is fully withdrawn.
                relink = false
                releaseCommunicationRoute()
                sleep(300)
            }
            heard = false
            if (device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && !tookCommunicationRoute) takeCommunicationRoute(device)
            val wantStereo = device == null || device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC || device.channelCounts.any { it >= 2 }
            val rec = try { open(wantStereo) } catch (e: UnsupportedOperationException) { open(false) }
            try {
                val channels = rec.channelCount
                if (device != null) rec.preferredDevice = device
                rec.startRecording()
                check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "in use by another app" }

                val input = FloatArray(CHUNK_FRAMES * channels)
                val stamp = AudioTimestamp()
                var frames = 0L
                var chunks = 0
                var clipping = Clipping.NONE
                var clipUntil = 0L
                while (alive) {
                    var got = 0
                    while (got < input.size && alive) {
                        val n = rec.read(input, got, input.size - got, AudioRecord.READ_BLOCKING)
                        check(n > 0) { "read error $n" }
                        got += n
                    }
                    if (!alive) return
                    val timeNs = if (rec.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                        stamp.nanoTime + (frames - stamp.framePosition) * 1_000_000_000L / RATE
                    else System.nanoTime() - CHUNK_NS
                    frames += CHUNK_FRAMES

                    val out = ShortArray(CHUNK_FRAMES * 2)
                    var l = 0f; var r = 0f; var raw = 0f
                    val g = gain
                    for (i in 0 until CHUNK_FRAMES) {
                        val a = input[i * channels] * g
                        val b = if (channels > 1) input[i * channels + 1] * g else a
                        raw = maxOf(raw, abs(input[i * channels]), abs(input[i * channels + channels - 1]))
                        l = maxOf(l, abs(a)); r = maxOf(r, abs(b))
                        out[i * 2] = (a.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                        out[i * 2 + 1] = (b.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                    }
                    sink?.onAudio(out, timeNs)
                    val now = System.nanoTime()
                    val clip = when { raw >= FULL_SCALE -> Clipping.MIC; maxOf(l, r) >= FULL_SCALE -> Clipping.GAIN; else -> Clipping.NONE }
                    if (clip != Clipping.NONE) {
                        clipping = clip
                        clipUntil = now + CLIP_HOLD_NS
                        if (sink != null) clippedInTake = true
                    } else if (now > clipUntil) clipping = Clipping.NONE
                    if (alive) _levels.value = Levels(l, r, clipping, clippedInTake)

                    if (l > 0f || r > 0f) heard = true
                    if (chunks++ % 25 == 5) checkRoute(rec, chunks, channels)
                    if (relink) return
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
            }
        }

        private fun checkRoute(rec: AudioRecord, chunks: Int, channels: Int) {
            val routed = rec.routedDevice
            val name = routed?.let { describe(it).name }
            val silenced = rec.activeRecordingConfiguration?.isClientSilenced == true
            val wrong = device != null && routed != null && (routed.type != device.type || routed.address != device.address)
            val refused = wrong && device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                am.communicationDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            when {
                refused && relinks < MAX_RELINKS -> {
                    // Wait a little longer each time; every attempt costs a moment of the fallback mic.
                    report(name, "${device.productName} refused the mic link, trying again…", true)
                    if (chunks > 200 * (relinks + 1)) {
                        relinks++
                        relink = true
                        Log.w(TAG, "mic link refused, retry $relinks")
                    }
                }
                refused -> report(name, "${device.productName} keeps refusing the mic link. Wear them, disconnect them from " +
                    "other phones or computers, then tap them in the Mic tab to retry. Using $name for now.", true)
                silenced -> report(name, "Android is muting this mic (another app or the privacy toggle)", true)
                wrong && chunks > 50 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET && !tookCommunicationRoute -> {
                    // LE Audio mics normally follow the preferred device alone; some need the call route too.
                    if (!takeCommunicationRoute(device)) report(name, "Could not switch to ${device.productName}", true)
                }
                wrong && chunks > 100 -> report(name, "Android is using $name instead of ${device.productName}", true)
                wrong -> report(name, "Switching…", false)
                device != null && !heard && chunks > 250 -> report(name, "$name is connected but sending no sound", true)
                device != null && !heard -> report(name, "Waiting for sound…", false)
                missingName != null -> report(name, "$missingName is not connected", true)
                else -> {
                    // The route looks right for a few seconds even when the headset is about to refuse.
                    if (chunks > 400) relinks = 0
                    report(name, null, false, channels > 1)
                }
            }
        }
    }

    companion object {
        private const val TAG = "UniCam.Audio"
        private const val MAX_RELINKS = 3
        /** Just under 1, as codecs and resampling shave a little off a flattened peak. */
        private const val FULL_SCALE = 0.985f
        private const val CLIP_HOLD_NS = 1_500_000_000L
        const val RATE = 48_000
        const val CHUNK_FRAMES = 960
        const val CHUNK_NS = CHUNK_FRAMES * 1_000_000_000L / RATE

        private val KINDS = mapOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC to "Built in",
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO to "Bluetooth",
            AudioDeviceInfo.TYPE_BLE_HEADSET to "Bluetooth LE Audio",
            AudioDeviceInfo.TYPE_WIRED_HEADSET to "Wired",
            AudioDeviceInfo.TYPE_USB_DEVICE to "USB",
            AudioDeviceInfo.TYPE_USB_HEADSET to "USB",
            AudioDeviceInfo.TYPE_USB_ACCESSORY to "USB",
            AudioDeviceInfo.TYPE_LINE_ANALOG to "Line in",
            AudioDeviceInfo.TYPE_LINE_DIGITAL to "Digital in",
            AudioDeviceInfo.TYPE_DOCK to "Dock",
            AudioDeviceInfo.TYPE_DOCK_ANALOG to "Dock",
        )
    }
}
