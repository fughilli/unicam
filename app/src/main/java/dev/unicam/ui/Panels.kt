package dev.unicam.ui

import android.hardware.camera2.CameraMetadata as CM
import android.media.MediaRecorder.AudioSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.unicam.*
import android.util.Size
import kotlin.math.roundToInt

enum class Tab(val label: String) { THERMAL("Thermal"), MIC("Mic"), EXPOSURE("Exposure"), FOCUS("Focus"), COLOR("Color"), ISP("ISP"), VIDEO("Video"), TOOLS("Tools") }

private typealias Update = ((Settings) -> Settings) -> Unit

@Composable
fun PanelContent(tab: Tab, s: Settings, lens: Lens, cam: CameraState, audio: AudioState, lenses: List<Lens>, retryMic: () -> Unit, update: Update, thermal: @Composable () -> Unit) {
    val idle = cam.rec == RecState.IDLE
    when (tab) {
        Tab.THERMAL -> thermal()
        Tab.MIC -> MicPanel(s, audio, update, retryMic)
        Tab.EXPOSURE -> ExposurePanel(s, lens, cam.readout, update)
        Tab.FOCUS -> FocusPanel(s, lens, cam.readout, update)
        Tab.COLOR -> ColorPanel(s, lens, cam.readout, update)
        Tab.ISP -> IspPanel(s, lens, idle, update)
        Tab.VIDEO -> VideoPanel(s, lens, lenses, idle, update)
        Tab.TOOLS -> ToolsPanel(s, lens, update)
    }
}

@Composable
private fun MicPanel(s: Settings, audio: AudioState, update: Update, retry: () -> Unit) {
    audio.status?.let { Note(it, audio.warning) }
    MicRow("Automatic", "Android decides which mic to use", s.micKey == null) { update { it.copy(micKey = null) } }
    audio.mics.forEach { m -> MicRow(m.name, m.detail, s.micKey == m.key) {
        if (s.micKey == m.key && audio.warning) retry() else update { it.copy(micKey = m.key) }
    } }
    if (s.micKey != null && audio.mics.none { it.key == s.micKey })
        MicRow(s.micKey.substringBefore('|'), "Not connected. Recording uses the phone mic until it returns.", true) {}
    if (audio.mics.none { it.bluetooth })
        Note("No Bluetooth mic found. Pair it in Android settings and check that it is allowed for calls; it then shows up here.")

    Dial("Gain", s.gainDb, -12f..24f, "%+.0f dB".format(s.gainDb)) { v -> update { it.copy(gainDb = v.roundToInt().toFloat()) } }
    val delayKey = s.micKey ?: Settings.BUILT_IN
    val delay = s.delayFor(s.micKey)
    Dial("Sync: this mic is late by", delay.toFloat(), 0f..500f, "$delay ms") { v ->
        update { it.copy(micDelayMs = it.micDelayMs + (delayKey to (v / 5).roundToInt() * 5)) }
    }
    Note("Bluetooth adds a delay that differs per mic. Film a clap: if the sound comes after the picture, raise this. It is remembered for each mic.")
    Choice("Phone-side processing", listOf(
        "Auto" to null, "Camcorder" to AudioSource.CAMCORDER, "Plain" to AudioSource.MIC,
        "Unprocessed" to AudioSource.UNPROCESSED, "Speech" to AudioSource.VOICE_RECOGNITION, "Call (noise removal)" to AudioSource.VOICE_COMMUNICATION,
    ), s.audioSource) { v -> update { it.copy(audioSource = v) } }
}

@Composable
private fun MicRow(name: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary else Color(0x26FFFFFF))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Text(name, color = if (selected) Color.Black else Color.White, fontSize = 16.sp)
        Text(detail, color = if (selected) Color(0xB3000000) else Dim, fontSize = 13.sp)
    }
}

@Composable
private fun ExposurePanel(s: Settings, l: Lens, r: Readout, update: Update) {
    Choice("Mode", l.exposures.map { it.label to it }, s.exposure) { mode ->
        // Start from what auto exposure was using, so the picture does not jump.
        update { it.copy(exposure = mode, iso = r.iso ?: it.iso, shutterNs = r.shutterNs ?: it.shutterNs, aeLock = false) }
    }
    val manual = s.exposure == Exposure.MANUAL
    if (manual || s.exposure == Exposure.SHUTTER) {
        val max = minOf(l.shutterRange.upper, 1_000_000_000L / s.fps)
        Dial("Shutter", s.shutterNs.toFloat(), l.shutterRange.lower.toFloat()..max.toFloat(), shutterLabel(s.shutterNs), log = true) { v ->
            update { it.copy(shutterNs = v.toLong()) }
        }
        Choice("Presets", (listOf(s.fps, s.fps * 2, 50, 60, 100, 120, 250, 500, 1000).distinct().sorted().filter { it >= s.fps })
            .map { "1/$it" to 1_000_000_000L / it }, s.shutterNs) { v -> update { it.copy(shutterNs = v) } }
    }
    if (manual || s.exposure == Exposure.ISO)
        Dial("ISO", s.iso.toFloat(), l.isoRange.lower.toFloat()..l.isoRange.upper.toFloat(), "${s.iso}", log = true) { v ->
            update { it.copy(iso = v.roundToInt()) }
        }
    if (!manual) {
        Dial("Exposure compensation", s.ev.toFloat(), l.evRange.lower.toFloat()..l.evRange.upper.toFloat(), "%+.1f EV".format(s.ev * l.evStep)) { v ->
            update { it.copy(ev = v.roundToInt()) }
        }
        Toggle("Lock exposure", s.aeLock) { v -> update { it.copy(aeLock = v) } }
    }
    Choice("Anti-flicker", listOf<Pair<String, Int?>>("Default" to null) + modes(l.antibandingModes,
        CM.CONTROL_AE_ANTIBANDING_MODE_OFF to "Off", CM.CONTROL_AE_ANTIBANDING_MODE_50HZ to "50 Hz",
        CM.CONTROL_AE_ANTIBANDING_MODE_60HZ to "60 Hz", CM.CONTROL_AE_ANTIBANDING_MODE_AUTO to "Auto"), s.antibanding,
        enabled = !manual) { v -> update { it.copy(antibanding = v) } }
}

@Composable
private fun FocusPanel(s: Settings, l: Lens, r: Readout, update: Update) {
    if (l.nearestFocus <= 0f || !l.manualSensor) return Note("This lens has no manual focus. Tap the picture to set focus and exposure where supported.")
    Toggle("Manual focus", s.manualFocus) { v -> update { it.copy(manualFocus = v, focusDiopters = r.focusDiopters ?: it.focusDiopters) } }
    if (s.manualFocus) Dial("Distance", s.focusDiopters, 0f..l.nearestFocus, focusLabel(s.focusDiopters)) { v -> update { it.copy(focusDiopters = v) } }
    else Note("Continuous autofocus. Tap the picture to hold focus and exposure on a spot.")
}

@Composable
private fun ColorPanel(s: Settings, l: Lens, r: Readout, update: Update) {
    val names = mapOf(
        CM.CONTROL_AWB_MODE_AUTO to "Auto", CM.CONTROL_AWB_MODE_DAYLIGHT to "Daylight", CM.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
        CM.CONTROL_AWB_MODE_SHADE to "Shade", CM.CONTROL_AWB_MODE_TWILIGHT to "Twilight", CM.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
        CM.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent", CM.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Warm fluorescent",
    )
    val manual = -1
    Choice("White balance", names.filterKeys { it in l.awbModes }.map { it.value to it.key } + if (l.canSetKelvin) listOf("Kelvin" to manual) else emptyList(),
        if (s.manualWb) manual else s.awbMode) { v ->
        update { if (v == manual) it.copy(manualWb = true, kelvin = r.kelvin ?: it.kelvin) else it.copy(manualWb = false, awbMode = v) }
    }
    if (s.manualWb) {
        val range = l.nativeKelvin?.let { it.lower.toFloat()..it.upper.toFloat() } ?: 2000f..10000f
        Dial("Temperature", s.kelvin.toFloat(), range, "${s.kelvin} K", log = true) { v -> update { it.copy(kelvin = (v / 50).roundToInt() * 50) } }
        Dial("Tint", s.tint.toFloat(), -50f..50f, "%+d".format(s.tint)) { v -> update { it.copy(tint = v.roundToInt()) } }
        if (l.nativeKelvin == null) Note("This camera has no direct colour temperature control, so Kelvin values are approximate.")
    } else Toggle("Lock white balance", s.awbLock) { v -> update { it.copy(awbLock = v) } }

    Choice("Tone curve", l.tones.map { it.label to it }, s.tone, enabled = !s.hdr) { v -> update { it.copy(tone = v) } }
    if (s.hdr) Note("HDR uses its own tone curve.")
    else when (s.tone) {
        Tone.GAMMA -> Dial("Gamma", s.gamma, 1f..5f, "%.1f".format(s.gamma)) { v -> update { it.copy(gamma = v) } }
        Tone.FLAT -> {
            Dial("Flatness", s.flatness, 0f..1f, "%.0f%%".format(s.flatness * 100)) { v -> update { it.copy(flatness = v) } }
            Note("Looks washed out on purpose, to keep highlights and shadows for grading. It is 8-bit and not a standard log format, so grade it by eye.")
        }
        else -> Unit
    }
}

@Composable
private fun IspPanel(s: Settings, l: Lens, idle: Boolean, update: Update) {
    @Composable
    fun stage(title: String, available: IntArray, off: Int, fast: Int, hq: Int, minimal: Int?, value: Int?, set: Settings.(Int?) -> Settings) {
        val named = listOfNotNull(off to "Off", minimal?.let { it to "Minimal" }, fast to "Fast", hq to "High quality")
        Choice(title, listOf<Pair<String, Int?>>("Default" to null) + modes(available, *named.toTypedArray()), value) { v -> update { it.set(v) } }
    }
    Choice("Stabilization" + if (idle) "" else " (fixed while recording)", l.stabilizations.map { it.label to it }, s.stabilization, idle) { v ->
        update { it.copy(stabilization = v) }
    }
    stage("Noise reduction", l.noiseModes, CM.NOISE_REDUCTION_MODE_OFF, CM.NOISE_REDUCTION_MODE_FAST, CM.NOISE_REDUCTION_MODE_HIGH_QUALITY,
        CM.NOISE_REDUCTION_MODE_MINIMAL, s.noiseReduction) { copy(noiseReduction = it) }
    stage("Sharpening", l.edgeModes, CM.EDGE_MODE_OFF, CM.EDGE_MODE_FAST, CM.EDGE_MODE_HIGH_QUALITY, null, s.edge) { copy(edge = it) }
    stage("Lens shading correction", l.shadingModes, CM.SHADING_MODE_OFF, CM.SHADING_MODE_FAST, CM.SHADING_MODE_HIGH_QUALITY, null, s.shading) { copy(shading = it) }
    stage("Distortion correction", l.distortionModes, CM.DISTORTION_CORRECTION_MODE_OFF, CM.DISTORTION_CORRECTION_MODE_FAST,
        CM.DISTORTION_CORRECTION_MODE_HIGH_QUALITY, null, s.distortion) { copy(distortion = it) }
    stage("Colour fringing correction", l.aberrationModes, CM.COLOR_CORRECTION_ABERRATION_MODE_OFF, CM.COLOR_CORRECTION_ABERRATION_MODE_FAST,
        CM.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY, null, s.aberration) { copy(aberration = it) }
    stage("Hot pixel correction", l.hotPixelModes, CM.HOT_PIXEL_MODE_OFF, CM.HOT_PIXEL_MODE_FAST, CM.HOT_PIXEL_MODE_HIGH_QUALITY, null, s.hotPixel) { copy(hotPixel = it) }
    Note("Only what this lens reports as supported is listed. High quality may be ignored, or lower the frame rate, at 60 fps.")
}

@Composable
private fun VideoPanel(s: Settings, l: Lens, lenses: List<Lens>, idle: Boolean, update: Update) {
    if (!idle) Note("These are fixed while recording.")
    Choice("Camera", lenses.map { it.label to it.key }, l.key, idle) { v -> update { it.copy(lensKey = v, zoom = 1f) } }
    val size = Size(s.width, s.height)
    Choice("Resolution", l.sizes.map { sizeLabel(it) to it }, size, idle) { v -> update { it.copy(width = v.width, height = v.height) } }
    Choice("Frame rate", l.rates(size).map { "$it" to it }, s.fps, idle) { v -> update { it.copy(fps = v) } }
    Choice("Codec", Codec.entries.filter { VideoSpec.supports(it) && (!s.hdr || VideoSpec.supportsHdr(it)) }.map { it.label to it }, s.codec, idle) { v ->
        update { it.copy(codec = v) }
    }
    if (l.hdr) Toggle("10-bit HDR (HLG)", s.hdr, idle) { v -> update { it.copy(hdr = v, codec = if (v && it.codec == Codec.AVC) Codec.HEVC else it.codec) } }
    val max = VideoSpec.maxBitrateMbps(s.codec)
    Choice("Bitrate", listOf("Auto (${s.autoBitrateMbps()} Mbps)" to 0) + listOf(20, 50, 80, 100, 150, 200, 300).filter { it <= max }.map { "$it" to it },
        s.bitrateMbps, idle) { v -> update { it.copy(bitrateMbps = v) } }
    val mbPerMin = (s.effectiveBitrateMbps() * 60 / 8f).roundToInt()
    Note("About $mbPerMin MB per minute.")
}

@Composable
private fun ToolsPanel(s: Settings, l: Lens, update: Update) {
    if (l.hasTorch) {
        Toggle("Light", s.torch) { v -> update { it.copy(torch = v) } }
        if (l.torchMax > 1) {
            val level = if (s.torchLevel > 0) s.torchLevel else l.torchDefault
            Dial("Light strength", level.toFloat(), 1f..l.torchMax.toFloat(), "$level / ${l.torchMax}") { v -> update { it.copy(torchLevel = v.roundToInt()) } }
        }
    }
    Choice("Timer", listOf("Off" to 0, "3 s" to 3, "5 s" to 5, "10 s" to 10), s.timerSec) { v -> update { it.copy(timerSec = v) } }
    Toggle("Grid", s.grid) { v -> update { it.copy(grid = v) } }
    Toggle("Horizon level", s.level) { v -> update { it.copy(level = v) } }
    if (l.hasLaser) {
        Toggle("Laser depth map", s.depthMap) { v -> update { it.copy(depthMap = v) } }
        if (s.depthMap) Note("The laser rangefinder's 8 × 8 zones, in metres. Empty zones had no reading. Only on the screen, not in photos or video.")
    }
    Note("Either volume key starts and stops recording.")
}

private fun modes(available: IntArray, vararg names: Pair<Int, String>): List<Pair<String, Int?>> =
    names.filter { it.first in available }.map { it.second to it.first }

fun sizeLabel(s: Size): String {
    val name = when (s.height.takeIf { s.width * 9 == s.height * 16 }) {
        4320 -> "8K"; 2160 -> "4K"; 1440 -> "1440p"; 1080 -> "1080p"; 720 -> "720p"
        else -> "${s.width}×${s.height}"
    }
    return if (s.width * 3 == s.height * 4) "$name (4:3)" else name
}
