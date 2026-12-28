package dev.unicam.ui

import android.content.Intent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsetsController
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.animation.core.animateFloatAsState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.activity.compose.LocalActivity
import android.content.pm.ActivityInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as DrawSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.unicam.*
import android.util.Size
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

@Composable
fun PermissionScreen(granted: StateFlow<Boolean>, needed: Array<String>, recheck: () -> Unit, content: @Composable () -> Unit) {
    val ok by granted.collectAsStateWithLifecycle()
    if (ok) return content()
    var asked by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { asked = true; recheck() }
    LaunchedEffect(Unit) { if (!asked) launcher.launch(needed) }
    Column(Modifier.fillMaxSize().background(Color.Black).padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("UniCam needs the camera and microphone to record video.", color = Color.White, fontSize = 18.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        Button(onClick = { launcher.launch(needed) }) { Text("Allow access") }
        if (asked) {
            Spacer(Modifier.height(12.dp))
            Button(onClick = {
                context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null)))
            }) { Text("Open app settings") }
        }
    }
}

@Composable
fun CameraScreen(vm: CameraViewModel) {
    HoldPortrait()
    val s by vm.settings.collectAsStateWithLifecycle()
    val cam by vm.camera.state.collectAsStateWithLifecycle()
    val audio by vm.audio.state.collectAsStateWithLifecycle()
    val countdown by vm.countdown.collectAsStateWithLifecycle()
    val align by vm.align.collectAsStateWithLifecycle()
    val adjust by vm.adjust.collectAsStateWithLifecycle()
    val lens = vm.lensFor(s)
    if (lens == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), Alignment.Center) { Text("No usable camera found", color = Color.White) }
        return
    }

    val backdrop = remember { Backdrop() }
    var tab by rememberSaveable { mutableStateOf<Tab?>(null) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) } // 0..1 in the preview
    LaunchedEffect(lens.key) { focusPoint = null }
    val roll = rememberRoll { vm.turnTo(it) }
    val device by vm.device.collectAsStateWithLifecycle()

    Immersive()
    LocalConfiguration.current // Recompose on rotate and fold so the display rotation below is current.
    val displayDegrees = when (LocalView.current.display?.rotation) {
        Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
    }

    // Nothing but the phone's own turn, unless Android insists on rotating the screen as well.
    val turn = (720 - device - displayDegrees) % 360
    val across = turn % 180 != 0
    LaunchedEffect(displayDegrees) { vm.camera.setDisplay(displayDegrees) }
    SideEffect { backdrop.turn = if (cam.combined) 0 else (360 - displayDegrees) % 360 }
    // The combined picture is never mirrored, unlike a plain front camera preview.
    fun toSensor(x: Float, y: Float) = if (cam.combined)
        VideoMath.uprightToSensor(x, y, VideoMath.recordingRotation(cam.sensorOrientation, (360 - displayDegrees) % 360, lens.front))
        else VideoMath.viewToSensor(x, y, cam.sensorOrientation, displayDegrees, lens.front)

    CompositionLocalProvider(LocalTurn provides animateTurn(turn)) { BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        // The picture may use the whole display; what is read or touched keeps clear of cutouts and system bars.
        val insets = WindowInsets.safeDrawing.asPaddingValues()
        val direction = LocalLayoutDirection.current
        val left = insets.calculateLeftPadding(direction); val right = insets.calculateRightPadding(direction)
        val top = insets.calculateTopPadding(); val bottom = maxOf(insets.calculateBottomPadding(), 12.dp)
        // One layout tree for every shape of screen: recreating the preview would interrupt a recording.
        val side = maxWidth > maxHeight || maxWidth >= 600.dp
        // Lining up has its own buttons, which must stay within reach.
        val open = !s.controlsHidden || align != null || adjust != null
        val sheet = rememberDrawer(open)
        val openness = sheet.position
        // The controls slide over the picture, which keeps its size.
        val rail = HANDLE + 104.dp
        val areaW = maxWidth - left - right
        val areaH = maxHeight - top - bottom
        val drawer = minOf(320.dp, (areaW - rail) * 0.6f)
        // Glides between the shapes of photos and video. Turning the phone still switches at once.
        val video by animateFloatAsState(lens.frame(s, cam.combined).let { it.width.toFloat() / it.height }, tween(250), label = "shape")
        val upright = (cam.sensorOrientation + displayDegrees) % 180 != 0
        val aspect = if (upright) 1 / video else video
        val w = if (side) minOf(maxWidth, maxHeight * aspect) else minOf(areaW, areaH * aspect)
        val h = w / aspect
        // Upright, the picture moves up under the status bar if the bar below needs the room.
        val y = if (side) (maxHeight - h) / 2 else (maxHeight - bottom - BAR - h).coerceIn(0.dp, top)

        Box(
            Modifier.align(Alignment.TopStart).offset(x = (maxWidth - w) / 2, y = y).size(w, h)
                .onGloballyPositioned { backdrop.bounds = it.boundsInRoot() }
                .pointerInput(lens.key, displayDegrees, cam.sensorOrientation, cam.combined, adjust != null) {
                    if (adjust == null) detectPinch { zoom -> vm.update { it.copy(zoom = it.zoom * zoom) } }
                    else detectTransformGestures { at, pan, zoom, turn ->
                        val to = at + pan
                        vm.adjustBy(toSensor(at.x / size.width, at.y / size.height), toSensor(to.x / size.width, to.y / size.height), zoom, turn * Math.PI / 180)
                    }
                }
                .pointerInput(lens.key, displayDegrees, cam.sensorOrientation, cam.combined) {
                    fun focus(p: Offset) {
                        val at = Offset(p.x / size.width, p.y / size.height)
                        focusPoint = at
                        vm.camera.focusAt(toSensor(at.x, at.y))
                    }
                    // With the thermal picture up, a tap measures and a long press focuses.
                    detectTapGestures(onLongPress = { if (cam.combined && vm.align.value == null) focus(it) }) { p ->
                        val (u, v) = toSensor(p.x / size.width, p.y / size.height)
                        when {
                            vm.align.value != null -> vm.alignTap(u, v)
                            vm.adjust.value != null -> focus(p)
                            cam.combined -> vm.thermal.toggleSpot(u, v)
                            else -> focus(p)
                        }
                    }
                }
                .pointerInput(lens.key, displayDegrees, cam.sensorOrientation, cam.combined) {
                    // Takes the finger only when it lands on a measuring point, and leaves the rest to the other gestures.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val (u, v) = toSensor(down.position.x / size.width, down.position.y / size.height)
                        val held = (if (cam.combined && vm.align.value == null && vm.adjust.value == null) vm.thermal.spotNear(u, v) else null) ?: return@awaitEachGesture
                        fun move(p: Offset) { val (x, y) = toSensor(p.x / size.width, p.y / size.height); vm.thermal.moveSpot(held, x, y) }
                        val start = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume(); move(change.position) } ?: return@awaitEachGesture
                        drag(start.id) { it.consume(); move(it.position) }
                    }
                }
        ) {
            // A surface the camera has drawn to keeps its old size for OpenGL, so the combined picture gets its own.
            key(cam.combined) { Preview(vm.camera, cam.previewSize) { backdrop.view = it } }
            Curtain(vm, s.photoMode)
            if (s.depthMap && lens.hasLaser) {
                val frame = lens.frame(s, cam.combined)
                val camera = remember(lens.key, frame, s.zoom) { lens.intrinsics(frame.width.toDouble() / frame.height, s.zoom.toDouble()) }
                DepthMap(vm.camera, camera, turn) { u, v ->
                    if (cam.combined) VideoMath.sensorToUpright(u, v, VideoMath.recordingRotation(cam.sensorOrientation, (360 - displayDegrees) % 360, lens.front))
                    else VideoMath.sensorToView(u, v, cam.sensorOrientation, displayDegrees, lens.front)
                }
            }
            Overlay(s, focusPoint, roll, turn, cam.readout.focused)
            Blink(vm)
            if (countdown > 0) Text("$countdown", color = Color.White, fontSize = 96.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center).upright())
        }

        // While the mic is off or starting, the drawer keeps the layout it had when the mic was last on.
        var heard by remember { mutableStateOf(audio) }
        SideEffect { if (audio.activeName != null) heard = audio }
        val mic = if (audio.activeName == null && audio.status == null) heard else audio
        val meter = @Composable { if (s.photoMode) Spacer(Modifier.height(METER)) else Meter(vm.audio, mic) { if (!sheet.open) { tab = Tab.MIC; vm.update { it.copy(controlsHidden = false) } } } }
        val notes = @Composable {
            if (!s.photoMode && audio.warning && !open) audio.status?.let { Note(it, warning = true) }
            val photoNote by vm.photoNote.collectAsStateWithLifecycle()
            photoNote?.let { note ->
                LaunchedEffect(note) { delay(3000); vm.clearPhotoNote() }
                Note(note, warning = note.startsWith("Could"))
            }
            cam.message?.let { message ->
                LaunchedEffect(message) { delay(8000); vm.camera.clearMessage() }
                Note(message, warning = true)
            }
            val auto by vm.auto.collectAsStateWithLifecycle()
            auto?.let {
                Note(it)
                Chip("Stop", false) { vm.stopAuto() }
            }
        }
        val show = { it: Boolean -> vm.update { s -> s.copy(controlsHidden = !it) } }
        val controls: @Composable ColumnScope.() -> Unit = {
            if (adjust != null) AdjustCard(vm, s) else align?.let { AlignCard(vm, it, s) } ?: tab?.let { t ->
                Column(
                    (if (side || across) Modifier.weight(1f, fill = false) else Modifier.heightIn(max = areaH * 0.42f))
                        .fillMaxWidth().fadingScroll(vertical = true)
                ) { PanelContent(t, s, lens, cam, audio, vm.lenses, vm.audio::retry, vm::update) { ThermalPanel(vm, s, cam) } }
            }
            Row(Modifier.fadingScroll(vertical = false).padding(vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
                Tab.entries.forEach { t -> Chip(t.label, tab == t) { tab = if (tab == t) null else t } }
            }
            // On a short screen an open panel needs their room.
            val room = if (side) (if (across) drawer else areaH) else if (across) areaW else 480.dp
            if (room >= 480.dp || (tab == null && align == null && adjust == null)) {
                ZoomRow(s, lens, vm)
                MicStrip(vm.audio, mic, off = s.photoMode) { tab = if (tab == Tab.MIC) null else Tab.MIC }
            }
        }
        // Keeps touches between the buttons from reaching the picture below.
        val solid = Modifier.pointerInput(Unit) { detectTapGestures { } }

        val density = LocalDensity.current
        var full by remember { mutableIntStateOf(with(density) { 260.dp.roundToPx() }) }
        val drags = if (align == null && adjust == null) Modifier.drags(sheet, side, turn, { if (side) with(density) { drawer.toPx() } else full.toFloat() }, show) else Modifier
        // What the bar and the drawer leave free, for everything that is read there.
        Box(Modifier.padding(start = left, top = top, end = right, bottom = bottom).layout { m, c ->
            val out = openness.value
            val w = if (side) c.maxWidth - rail.roundToPx() - (out * drawer.toPx()).roundToInt() else c.maxWidth
            val h = if (side) c.maxHeight else c.maxHeight - BAR.roundToPx() - (out * full).roundToInt()
            val p = m.measure(Constraints.fixed(w.coerceAtLeast(0), h.coerceAtLeast(0)))
            layout(p.width, p.height) { p.place(0, 0) }
        }.turned(turn)) {
            Hud(Modifier.align(Alignment.TopStart), vm, s, cam, focusPoint != null) { focusPoint = null; vm.camera.focusAt(null) }
            Column(Modifier.align(Alignment.BottomStart).padding(8.dp).background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp)) { notes() }
        }
        // Turned, the controls get the shape they would have beside the buttons.
        val sheetContent = @Composable { size: Modifier ->
            Column(size.turned(turn), if (side || across) Arrangement.Bottom else Arrangement.Top, content = controls)
        }
        if (side) {
            // The controls come out from behind the buttons, and the handle rides on their edge.
            Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().then(drags).then(if (sheet.showing) solid else Modifier)
                // Swiping in from the edge opens the drawer instead of going back.
                .then(if (sheet.open) Modifier else Modifier.systemGestureExclusion())) {
                // Keeps the buttons readable over a bright picture.
                Box(Modifier.matchParentSize().graphicsLayer { alpha = 1 - openness.value }.background(Brush.horizontalGradient(listOf(Color.Transparent, Color(0x99000000)))))
                if (sheet.showing) Frost(backdrop, { openness.value * 8 }, RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp), Modifier.matchParentSize())
                Row(Modifier.fillMaxHeight().padding(top = top, end = right, bottom = bottom)) {
                    if (align == null && adjust == null) Handle(sheet, true, show) else Spacer(Modifier.width(HANDLE))
                    if (sheet.showing) sheetContent(Modifier.revealSide { openness.value }.width(drawer).fillMaxHeight().padding(end = 12.dp, top = 10.dp, bottom = 10.dp))
                    Box(Modifier.width(rail - HANDLE).fillMaxHeight().padding(start = 20.dp, end = 8.dp)) {
                        // Keeps its place, unseen, while the drawer shows the full one.
                        Shutter(vm, cam, countdown > 0, lens, true) { Box(Modifier.graphicsLayer { alpha = 1 - openness.value }) { meter() } }
                    }
                }
            }
        } else Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().then(drags).then(solid)) {
                // The controls come up from behind the bar with the record button, and the handle rides on top of them.
                Box(Modifier.matchParentSize().background(Color(0x40000000)))
                if (sheet.showing) Frost(backdrop, { openness.value * 8 }, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp), Modifier.matchParentSize())
                Column(Modifier.fillMaxWidth().padding(start = left, end = right, bottom = bottom).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    if (align == null && adjust == null) Handle(sheet, false, show)
                    if (sheet.showing) sheetContent(Modifier.reveal({ openness.value }) { full = it }.fillMaxWidth().then(if (across) Modifier.height(minOf(320.dp, areaH * 0.5f)) else Modifier))
                    // Gives way to the full one in the controls.
                    Box(Modifier.reveal({ 1 - openness.value })) { meter() }
                    Shutter(vm, cam, countdown > 0, lens, false) { }
                }
            }
        }
    } }
}

/** The picture and buttons stay put when the phone turns. Clips are still watched whichever way the phone is held. */
@Composable
private fun HoldPortrait() {
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
}

/** Height of the bar with the record button, handle and level meter in portrait. */
private val BAR = 148.dp
private val METER = 28.dp

/** Two fingers moving apart or together. Sees them first and keeps them, so that they never also count as a tap or a drag. */
private suspend fun PointerInputScope.detectPinch(onZoom: (Float) -> Unit) = awaitEachGesture {
    do {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        if (event.changes.count { it.pressed } >= 2) {
            val zoom = event.calculateZoom()
            if (zoom != 1f) onZoom(zoom)
            event.changes.forEach { it.consume() }
        }
    } while (event.changes.any { it.pressed })
}

/** Covers the picture while the camera changes between photos and video, as the old one would be stretched to the new shape. */
@Composable
private fun Curtain(vm: CameraViewModel, photoMode: Boolean) {
    val seen = remember { booleanArrayOf(photoMode) }
    val dark = remember { Animatable(0f) }
    LaunchedEffect(photoMode) {
        if (photoMode != seen[0] && !vm.camera.state.value.combined) {
            seen[0] = photoMode
            dark.snapTo(1f)
            withTimeoutOrNull(500) { vm.camera.state.first { !it.ready } }
            withTimeoutOrNull(3000) { vm.camera.state.first { it.ready } }
            delay(150) // The first pictures are still on their way.
        }
        seen[0] = photoMode
        dark.animateTo(0f, tween(200))
    }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = dark.value }.background(Color.Black))
}

/** Goes dark for a moment when a photo is taken. */
@Composable
private fun Blink(vm: CameraViewModel) {
    val shots by vm.shots.collectAsStateWithLifecycle()
    val seen = remember { intArrayOf(shots) }
    val dark = remember { Animatable(0f) }
    LaunchedEffect(shots) { if (shots != seen[0]) { seen[0] = shots; dark.snapTo(0.8f); dark.animateTo(0f, tween(250)) } }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = dark.value }.background(Color.Black))
}

/** Hides the navigation bar, so that a swipe up from the bottom edge reaches the drawer. A second one still goes home. */
@Composable
private fun Immersive() {
    val view = LocalView.current
    DisposableEffect(view) {
        val c = view.windowInsetsController
        c?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c?.hide(android.view.WindowInsets.Type.navigationBars())
        onDispose { c?.show(android.view.WindowInsets.Type.navigationBars()) }
    }
}

@Composable
private fun Preview(engine: CameraEngine, size: Size?, onView: (SurfaceView) -> Unit) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            SurfaceView(context).apply {
                onView(this)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) = Unit
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) = engine.setSurface(h.surface, Size(w, hgt))
                    override fun surfaceDestroyed(h: SurfaceHolder) = engine.dropSurface(h.surface)
                })
            }
        },
        update = { v -> size?.let { v.holder.setFixedSize(it.width, it.height) } },
    )
}

@Composable
private fun Overlay(s: Settings, focus: Offset?, roll: Float?, turn: Int, focused: Boolean) {
    Canvas(Modifier.fillMaxSize()) {
        val line = Color(0x59FFFFFF)
        if (s.grid) for (i in 1..2) {
            drawLine(line, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height), 1.dp.toPx())
            drawLine(line, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3), 1.dp.toPx())
        }
        if (s.level && roll != null) {
            val half = size.minDimension * 0.18f
            val level = abs(roll) < 1f
            rotate(turn + if (level) 0f else -roll) {
                drawLine(if (level) Color(0xFF7CE38B) else Color.White, center - Offset(half, 0f), center + Offset(half, 0f), 2.dp.toPx())
            }
        }
        focus?.let {
            val d = 72.dp.toPx()
            drawRect(if (focused) Color(0xFF7CE38B) else Color(0xFFFFC857), Offset(it.x * size.width - d / 2, it.y * size.height - d / 2), DrawSize(d, d), style = Stroke(2.dp.toPx()))
        }
    }
}

@Composable
private fun Hud(modifier: Modifier, vm: CameraViewModel, s: Settings, cam: CameraState, focusHeld: Boolean, releaseFocus: () -> Unit) {
    val recording = cam.rec == RecState.RECORDING || cam.rec == RecState.PAUSED
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(recording) {
        elapsed = 0
        while (recording) { elapsed = vm.camera.elapsedNs() / 1_000_000_000; delay(100) }
    }
    Column(modifier.padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (recording) Text(
                (if (cam.rec == RecState.PAUSED) "Paused " else "● ") + "%d:%02d:%02d".format(elapsed / 3600, elapsed / 60 % 60, elapsed % 60),
                color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.background(if (cam.rec == RecState.PAUSED) Color(0xFF555555) else Color(0xFFC62828), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
            )
            val still = vm.lensFor(s)?.photoSize?.takeIf { s.photoMode && !cam.combined }
            Text(if (still != null) "%.0f MP".format(still.width * still.height / 1e6) else "${sizeLabel(Size(s.width, s.height))} ${s.fps}  ${s.codec.label}${if (s.hdr && !cam.combined) " HDR" else ""}", color = Color.White, fontSize = 13.sp,
                modifier = Modifier.background(Color(0x80000000), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
        }
        val r = cam.readout
        val parts = listOfNotNull(
            r.iso?.let { "ISO $it" }, r.shutterNs?.takeIf { it > 0 }?.let(::shutterLabel), r.kelvin?.let { "$it K" },
            r.focusDiopters?.let { "Focus ${focusLabel(it)}" }, "Boost".takeIf { r.lowLightBoost },
        )
        if (parts.isNotEmpty()) Text(parts.joinToString("   "), color = Color.White, fontSize = 13.sp,
            modifier = Modifier.padding(top = 6.dp).background(Color(0x80000000), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
        if (focusHeld) Box(Modifier.padding(top = 6.dp)) { Chip("Focus held · release", true, onClick = releaseFocus) }
    }
}

@Composable
private fun ZoomRow(s: Settings, l: Lens, vm: CameraViewModel) {
    val lo = l.zoomRange.lower; val hi = l.zoomRange.upper
    if (hi <= lo) return
    // Stops are where this camera's own lenses take over.
    val stops = remember(l.key) {
        val mine = vm.lenses.filter { it.cameraId == l.cameraId }
        val base = mine.firstOrNull { it.physicalId == null }?.equivalentMm
        (listOf(lo, 1f, 2f) + mine.mapNotNull { p -> if (p.physicalId == null || base == null) null else p.equivalentMm?.let { Math.round(it * 10f / base) / 10f } })
            .filter { it in lo..hi }.sorted().fold(listOf<Float>()) { acc, z -> if (acc.isNotEmpty() && z / acc.last() < 1.25f) acc else acc + z }
    }
    Dial("Zoom", s.zoom, lo..hi, "%.1f×".format(s.zoom), log = true) { v -> vm.update { it.copy(zoom = v) } }
    Row(Modifier.fadingScroll(vertical = false), Arrangement.spacedBy(8.dp)) {
        stops.forEach { z -> Chip(if (z % 1f == 0f) "%.0f×".format(z) else "%.1f×".format(z), abs(s.zoom - z) < 0.05f) { vm.update { it.copy(zoom = z) } } }
    }
}

/** Always visible, so you can see which mic is live, and that it hears you, before you record. */
/** [off] greys it out in place, for photos. */
@Composable
private fun MicStrip(engine: AudioEngine, audio: AudioState, off: Boolean, onClick: () -> Unit) {
    val levels by engine.levels.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).graphicsLayer { alpha = if (off) 0.4f else 1f }.clip(RoundedCornerShape(12.dp)).background(Color(0x26FFFFFF))
        .clickable(onClickLabel = "Mic settings", onClick = onClick).padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (off) "Mic: off for photos" else "Mic: ${audio.activeName ?: "starting…"}", Modifier.weight(1f), color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ClipLight(levels)
        }
        audio.status?.let { Text(it, color = if (audio.warning) Color(0xFFFFB4A9) else Dim, fontSize = 13.sp) }
        Spacer(Modifier.height(6.dp))
        Bars(levels, audio.stereo, Modifier.fillMaxWidth().height(if (audio.stereo) 12.dp else 6.dp))
    }
}

/** The slim level by the record button. Always [METER] high; a red outline stands in for the clipping light. */
@Composable
private fun Meter(engine: AudioEngine, audio: AudioState, onClick: () -> Unit) {
    val levels by engine.levels.collectAsStateWithLifecycle()
    val clipped = levels.clipping != Clipping.NONE || levels.clippedInTake
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxWidth().height(METER).padding(vertical = 2.dp).clip(shape).background(Color(0x26FFFFFF))
        .border(1.dp, if (clipped) Color(0xFFE53935) else Color.Transparent, shape)
        .clickable(onClickLabel = "Mic settings", onClick = onClick).padding(horizontal = 6.dp), Alignment.Center) {
        Bars(levels, audio.stereo, Modifier.fillMaxWidth().height(if (audio.stereo) 12.dp else 5.dp))
    }
}

@Composable
private fun Bars(levels: Levels, stereo: Boolean, modifier: Modifier) = Canvas(modifier) {
    fun bar(level: Float, y: Float) {
        val db = if (level > 0) 20 * log10(level) else -60f
        val color = when { levels.clipping != Clipping.NONE -> Color(0xFFE53935); db > -9 -> Color(0xFFFFC857); else -> Color(0xFF7CE38B) }
        drawRect(Color(0x33FFFFFF), Offset(0f, y), DrawSize(size.width, 5.dp.toPx()))
        drawRect(color, Offset(0f, y), DrawSize(size.width * ((db + 60) / 60).coerceIn(0f, 1f), 5.dp.toPx()))
    }
    bar(levels.left, 0f)
    if (stereo) bar(levels.right, 7.dp.toPx())
}

/**
 * Bright while clipping. Stays outlined for the rest of a take that clipped, so a missed peak is still noticed.
 * "MIC CLIP" means the sound was already distorted on arrival, which turning down the gain cannot fix.
 */
@Composable
private fun ClipLight(levels: Levels) {
    val now = levels.clipping != Clipping.NONE
    val red = Color(0xFFE53935)
    val shape = RoundedCornerShape(6.dp)
    Text(
        if (levels.clipping == Clipping.MIC) "MIC CLIP" else "CLIP",
        color = when { now -> Color.White; levels.clippedInTake -> Color(0xFFFFB4A9); else -> Color(0x4DFFFFFF) },
        fontSize = 12.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.background(if (now) red else Color.Transparent, shape)
            .border(1.dp, if (now || levels.clippedInTake) red else Color(0x33FFFFFF), shape).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** Every button has a slot of its own, which stays when the button goes, so that nothing moves between modes. */
@Composable
private fun Shutter(vm: CameraViewModel, cam: CameraState, counting: Boolean, lens: Lens, upright: Boolean, meter: @Composable () -> Unit) {
    val recording = cam.rec == RecState.RECORDING || cam.rec == RecState.PAUSED
    val left = @Composable {
        if (recording) if (cam.rec == RecState.PAUSED) IconButton(Icons.Resume, "Resume") { vm.camera.togglePause() } else IconButton(Icons.Pause, "Pause") { vm.camera.togglePause() }
        else {
            val clips by vm.clips.collectAsStateWithLifecycle()
            val thumb = rememberThumbnail(vm.clipStore, clips.firstOrNull(), 256)
            if (clips.isNotEmpty()) Box(
                Modifier.size(60.dp).border(2.dp, Color.White, CircleShape).clip(CircleShape).background(Color(0xFF333333))
                    .clickable(enabled = cam.rec == RecState.IDLE, role = Role.Button) { vm.openViewer() }
                    .semantics { contentDescription = "Play last clip" }
            ) { thumb?.let { Image(it, null, Modifier.fillMaxSize().upright(), contentScale = ContentScale.Crop) } }
        }
    }
    val photo = vm.settings.collectAsStateWithLifecycle().value.photoMode && !recording
    val enabled = cam.ready || recording
    val label = when { recording -> "Stop recording"; counting -> "Cancel timer"; photo -> "Take photo"; else -> "Start recording" }
    val record = @Composable {
        Box(
            Modifier.size(76.dp).border(4.dp, if (enabled) Color.White else Color.Gray, CircleShape).clip(CircleShape)
                .clickable(enabled = enabled, role = Role.Button) { vm.shutter() }.semantics { contentDescription = label },
            Alignment.Center,
        ) {
            val red = if (photo) (if (enabled) Color.White else Color.Gray) else if (enabled) Color(0xFFE53935) else Color(0xFF6B2B2A)
            if (recording || counting) Box(Modifier.size(30.dp).background(red, RoundedCornerShape(6.dp)))
            else Box(Modifier.size(58.dp).background(red, CircleShape))
        }
    }
    val mode = @Composable {
        Box(Modifier.size(76.dp, 44.dp), Alignment.Center) {
            if (cam.rec == RecState.SAVING) Text("Saving…", Modifier.upright(), color = Dim, fontSize = 14.sp)
            else if (!recording) ModeSwitch(photo, !counting, vm::setPhotoMode)
        }
    }
    val flip = @Composable {
        val other = vm.lenses.firstOrNull { it.front != lens.front && it.physicalId == null }
        Box(Modifier.size(44.dp)) {
            if (recording) { if (cam.combined) IconButton(Icons.Photo, "Take photo") { vm.takePhoto() } }
            else if (other != null && cam.rec == RecState.IDLE) IconButton(Icons.Flip, if (lens.front) "Switch to rear camera" else "Switch to front camera") { vm.update { it.copy(lensKey = other.key, zoom = 1f) } }
        }
    }
    val last = @Composable { Box(Modifier.size(60.dp), Alignment.Center) { left() } }
    if (upright) Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(12.dp, Alignment.Bottom), Alignment.CenterHorizontally) { meter(); flip(); mode() }
        Spacer(Modifier.height(12.dp))
        record()
        Spacer(Modifier.height(12.dp))
        Box(Modifier.weight(1f)) { last() }
    } else Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), Alignment.Center) { last() }
        record()
        Row(Modifier.weight(1f), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) { mode(); flip() }
    }
}

/** Tilt from the nearest upright position in degrees, or null when lying flat. Reports the device's quarter turn too. */
@Composable
private fun rememberRoll(onQuarter: (Int) -> Unit): Float? {
    val context = LocalContext.current
    var roll by remember { mutableStateOf<Float?>(null) }
    DisposableEffect(context) {
        var quarter = 0
        onQuarter(quarter) // The view model may hold a turn from before this screen was last closed.
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN) { roll = null; return }
                val nearest = (deg + 45) / 90 * 90
                roll = (deg - nearest).toFloat()
                // Hold the last turn until clearly past the diagonal, so it does not flicker there.
                val fromLast = abs((deg - quarter + 540) % 360 - 180)
                if (fromLast > 55) { quarter = nearest % 360; onQuarter(quarter) }
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }
    return roll
}
