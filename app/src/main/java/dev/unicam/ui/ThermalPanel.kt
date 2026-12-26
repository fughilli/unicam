package dev.unicam.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.unicam.usb.UsbCameras
import dev.unicam.Align
import dev.unicam.CameraState
import dev.unicam.CameraViewModel
import dev.unicam.thermal.Link
import dev.unicam.thermal.Palette
import dev.unicam.RecState
import dev.unicam.Settings
import dev.unicam.thermal.Thermal
import dev.unicam.thermal.ThermalMode
import kotlin.math.roundToInt

@Composable
fun ThermalPanel(vm: CameraViewModel, s: Settings, cam: CameraState) {
    val t by vm.thermal.state.collectAsStateWithLifecycle()
    val spots by vm.thermal.spots.collectAsStateWithLifecycle()
    val lens = vm.lensFor(s) ?: return
    val idle = cam.rec == RecState.IDLE

    t.message?.let { Note(it, warning = true) }
    if (t.link == Link.NONE) {
        Note("Plug a thermal camera into the phone's USB-C port. Supported: ${UsbCameras.drivers.joinToString { it.name }}.")
        Chip("Connect", false) { vm.thermal.retry() }
        return
    }
    if (t.link == Link.STARTING) return Note("Starting the ${t.camera}…")

    // A recording that began without the thermal picture cannot gain it part way.
    Choice("Picture", ThermalMode.entries.map { it.label to it }, s.thermalMode, idle || cam.combined) { v -> vm.update { it.copy(thermalMode = v) } }
    if (!idle && !cam.combined) Note("The thermal picture can be added after this recording.")
    if (s.thermalMode == ThermalMode.OFF) return

    Note("Tap to measure a point, drag to move it, tap it again to remove it. Long-press to focus.")
    if (spots.isNotEmpty()) Chip("Clear points", false) { vm.thermal.clearSpots() }
    Toggle("Mark hottest and coldest", s.showExtremes) { v -> vm.update { it.copy(showExtremes = v) } }

    if (s.thermalMode != ThermalMode.THERMAL) {
        Dial("Thermal strength", s.thermalOpacity, 0f..1f, "%.0f%%".format(s.thermalOpacity * 100)) { v -> vm.update { it.copy(thermalOpacity = v) } }
        val auto = s.thermalDistance == 0f
        Choice("Line up at", listOf("Automatic" to true, "Set by hand" to false), auto) { v -> vm.update { it.copy(thermalDistance = if (v) 0f else t.distance ?: 1f) } }
        if (auto) Note("Lined up for ${t.distance?.let { "%.1f m".format(it) } ?: "far away"}, ${t.source}. Things nearer or farther than that appear shifted.")
        else Dial("Distance", s.thermalDistance, 0.2f..20f, "%.2f m".format(s.thermalDistance), log = true) { v -> vm.update { it.copy(thermalDistance = v) } }
        val pose = vm.thermal.pose(s, lens)
        if (pose != null) Note(if (pose.byHand) "Lined up by hand." else if (pose.auto) "Lined up automatically." else if (pose.points == 0) "Not aligned for this lens yet, so the overlay is only roughly in place."
            else "Aligned from ${pose.points} points, typically %.1f pixels off.".format(pose.errorPx), warning = pose.points == 0 && !pose.byHand && !pose.auto)
        Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
            Chip("Line up automatically", true, idle) { vm.startAuto() }
            Chip("Move by hand", false) { vm.startAdjust() }
        }
        Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
            Chip("Align by tapping", false, idle) { vm.startAlign() }
            Chip("Turn 90°", false, idle) { vm.turnThermal() }
        }
    } else Chip("Turn 90°", false, idle) { vm.turnThermal() }

    Choice("Colours", Palette.entries.map { it.label to it }, s.palette) { v -> vm.update { it.copy(palette = v) } }
    Toggle("Lock colour range", s.thermalLock) { v ->
        val now = vm.thermal.currentRange()
        vm.update { it.copy(thermalLock = v, thermalLow = now?.first ?: it.thermalLow, thermalHigh = now?.second ?: it.thermalHigh) }
    }
    if (s.thermalLock) {
        Dial("Coldest colour", s.thermalLow, t.range.start..minOf(150f, t.range.endInclusive - 1), Thermal.degrees(s.thermalLow, s.fahrenheit)) { v ->
            vm.update { it.copy(thermalLow = v, thermalHigh = maxOf(it.thermalHigh, v + 1)) }
        }
        Dial("Hottest colour", s.thermalHigh, t.range.start + 1..t.range.endInclusive, Thermal.degrees(s.thermalHigh, s.fahrenheit)) { v ->
            vm.update { it.copy(thermalHigh = v, thermalLow = minOf(it.thermalLow, v - 1)) }
        }
    }
    Choice("Units", listOf("°C" to false, "°F" to true), s.fahrenheit) { v -> vm.update { it.copy(fahrenheit = v) } }

    Choice("Surface", listOf("As read" to 1f, "Skin 0.98" to 0.98f, "Most materials 0.95" to 0.95f, "Wood, brick 0.90" to 0.9f, "Oxidized metal 0.70" to 0.7f), s.emissivity) { v ->
        vm.update { it.copy(emissivity = v) }
    }
    Dial("Emissivity", s.emissivity, 0.1f..1f, "%.2f".format(s.emissivity)) { v -> vm.update { it.copy(emissivity = (v * 100).roundToInt() / 100f) } }
    if (s.emissivity < 1f) Dial("Surroundings it reflects", s.reflectedC, -20f..100f, Thermal.degrees(s.reflectedC, s.fahrenheit)) { v ->
        vm.update { it.copy(reflectedC = v.roundToInt().toFloat()) }
    }
    Note("Bare shiny metal mostly mirrors its surroundings. Stick on some tape or matte paint and measure that instead.")

    if (t.hasShutter) {
        Toggle("Calibrate automatically", s.thermalAutoCalibrate) { v -> vm.update { it.copy(thermalAutoCalibrate = v) } }
        Note("The camera's shutter clicks and the picture pauses for a moment. Without it, readings drift by several degrees while the camera warms up.")
        Chip(if (t.calibrating) "Calibrating…" else "Calibrate now", false, !t.calibrating) { vm.thermal.calibrate() }
    }
    Toggle("Save temperatures with photos (CSV)", s.thermalCsv) { v -> vm.update { it.copy(thermalCsv = v) } }
}

/** Shown while the overlay is dragged into place. */
@Composable
fun AdjustCard(vm: CameraViewModel, s: Settings) {
    val t by vm.thermal.state.collectAsStateWithLifecycle()
    val pose = vm.thermal.pose(s, vm.lensFor(s) ?: return) ?: return
    Column(Modifier.fillMaxWidth()) {
        Note("Drag the heat into place, pinch to resize it, twist to turn it. Tap to focus.")
        Note("Start with something 2 m or more away. Then line up something closer than 1 m: that move only corrects close-ups.")
        Note("Now lined up for ${t.distance?.let { "%.1f m".format(it) } ?: "far away"} · size %.0f%%".format(100 * pose.sensor.focal / pose.focal))
        Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
            Chip("Done", true) { vm.endAdjust(true) }
            Chip("Reset", false) { vm.resetAdjust() }
            Chip("Cancel", false) { vm.endAdjust(false) }
        }
    }
}

/** Walks through matching the two cameras. Takes the panel's place while it runs. */
@Composable
fun AlignCard(vm: CameraViewModel, a: Align, s: Settings) {
    Column(Modifier.fillMaxWidth()) {
        Note("Point at something small and hot, like a mug or a light bulb. When the green marker sits on it in the small picture, tap it in the big one.")
        Note("Do this 4 or more times: spread around the picture, some close (30 cm) and some far (2 m or more).")
        a.note?.let { Note(it, a.warning) }
        a.pose?.let { Note("${a.points.size} points, typically %.1f thermal pixels off.".format(it.errorPx), warning = it.errorPx > 4) }
        if (s.thermalDistance > 0) Dial("Distance to the object", s.thermalDistance, 0.2f..20f, "%.2f m".format(s.thermalDistance), log = true) { v ->
            vm.update { it.copy(thermalDistance = v) }
        }
        Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
            Chip("Save", true, a.points.isNotEmpty()) { vm.endAlign(true) }
            Chip("Undo", false, a.points.isNotEmpty()) { vm.undoAlign() }
            Chip("Cancel", false) { vm.endAlign(false) }
        }
    }
}
