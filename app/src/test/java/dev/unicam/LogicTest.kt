package dev.unicam

import dev.unicam.thermal.*
import dev.unicam.usb.*
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    private val ms = 1_000_000L

    @Test fun timelineCutsPauses() {
        val t = Timeline(1000 * ms)
        assertNull(t.map(999 * ms))
        assertEquals(500 * ms, t.map(1500 * ms)!!.outNs)
        t.pause(2000 * ms)
        assertNull(t.map(2500 * ms))
        t.resume(5000 * ms)
        assertEquals(Timeline.Position(1100 * ms, 1), t.map(5100 * ms))
        // A frame from before the pause that arrives late still lands where it belongs.
        assertEquals(Timeline.Position(900 * ms, 0), t.map(1900 * ms))
        t.stop(6000 * ms)
        assertNull(t.map(6000 * ms))
        assertEquals(2000 * ms, t.elapsed(9000 * ms))
    }

    @Test fun stoppingWhilePausedEndsAtThePause() {
        val t = Timeline(0); t.pause(100 * ms); t.stop(900 * ms); t.resume(950 * ms)
        assertEquals(100 * ms, t.stopNs)
        assertNull(t.map(960 * ms))
    }

    @Test fun alignerStaysContinuousAndTracksDrift() {
        val a = AudioAligner(20 * ms)
        a.accept(0) // The recorder always opens with one chunk of silence
        var last = -1L
        for (i in 0 until 180_000) { // One hour, with a mic clock 100 ppm fast and jittery timestamps
            val jitter = (i * 7919L % 11 - 5) * ms
            val real = (i * 20.0 * ms * 1.0001).toLong()
            val step = a.accept(real + jitter)
            assertFalse(step.drop); assertEquals(0, step.silentChunks)
            assertTrue(step.ptsNs > last); last = step.ptsNs
            if (i > 500) assertTrue(kotlin.math.abs(step.ptsNs - real) < 2 * ms)
        }
    }

    @Test fun alignerFillsGapsAndDropsOverlap() {
        val a = AudioAligner(20 * ms)
        a.accept(0)
        val s = a.accept(3020 * ms) // Three seconds lost to a reconnect
        assertEquals(150, s.silentChunks); assertEquals(20 * ms, s.ptsNs); assertEquals(3040 * ms, a.nextNs)
        assertTrue(a.accept(2000 * ms).drop); assertEquals(3040 * ms, a.nextNs)
    }

    @Test fun flatCurveIsMonotonicWithExactEnds() {
        for (f in listOf(0f, 0.5f, 1f)) {
            val c = VideoMath.flatCurve(f, 64)
            assertEquals(0f, c[0], 0f); assertEquals(1f, c[126], 1e-6f); assertEquals(1f, c[127], 1e-6f)
            for (i in 1 until 64) { assertTrue(c[i * 2] > c[i * 2 - 2]); assertTrue(c[i * 2 + 1] > c[i * 2 - 1]) }
        }
    }

    @Test fun tapsMapToTheSensor() {
        // Portrait rear camera: the top right of the screen is the start of the sensor's long edge, at the top.
        assertEquals(0f to 0f, VideoMath.viewToSensor(1f, 0f, 90, 0, false))
        assertEquals(0.2f to 0.7f, VideoMath.viewToSensor(0.2f, 0.7f, 90, 90, false))
        // The front preview is mirrored; a centre tap stays central everywhere.
        for (d in listOf(0, 90, 180, 270)) assertEquals(0.5f to 0.5f, VideoMath.viewToSensor(0.5f, 0.5f, 270, d, true))
    }

    @Test fun rotation() {
        assertEquals(90, VideoMath.recordingRotation(90, 0, false))
        assertEquals(0, VideoMath.recordingRotation(90, 270, false))
        assertEquals(180, VideoMath.recordingRotation(270, 90, true))
    }

    @Test fun kelvinGainsMoveTheRightWay() {
        val warm = VideoMath.gainsForKelvin(2800, 0); val cool = VideoMath.gainsForKelvin(8000, 0)
        assertTrue(warm[2] / warm[0] > cool[2] / cool[0])
    }

    // ---- Thermal ----

    /** Tapped points generated from a known pose, with [noise] pixels of error. */
    private fun taps(p: ThermalPose, n: Int, noise: Double, seed: Int): List<AlignPoint> {
        val r = kotlin.random.Random(seed)
        val out = mutableListOf<AlignPoint>()
        while (out.size < n) {
            val x = r.nextDouble(-0.6, 0.6); val y = r.nextDouble(-0.35, 0.35); val d = r.nextDouble(0.3, 3.0)
            val (tx, ty) = ThermalGeometry.rayToThermal(p, d).map(x, y) ?: continue
            if (tx !in 5.0..155.0 || ty !in 5.0..115.0) continue
            out += AlignPoint(x, y, tx + noise * r.nextDouble(-1.0, 1.0), ty + noise * r.nextDouble(-1.0, 1.0), d)
        }
        return out
    }

    @Test fun alignmentRecoversAKnownPose() {
        for ((orientation, turn) in listOf(90 to 0, 90 to 2, 270 to 1)) {
            val guess = ThermalGeometry.guess(orientation, turn, Ix1Driver.SENSOR)
            val truth = guess.copy(rx = 0.08, ry = -0.12, rz = 0.05, cx = guess.cx + 0.02, cy = guess.cy - 0.015, focal = 147.0)
            val solved = ThermalGeometry.solve(taps(truth, 8, 1.0, 5), guess)
            // Judge it on points it has not seen, including distances.
            val misses = taps(truth, 50, 0.0, 99).map { a ->
                val (x, y) = ThermalGeometry.rayToThermal(solved, a.diopters).map(a.rayX, a.rayY)!!
                kotlin.math.hypot(x - a.thermalX, y - a.thermalY)
            }
            assertTrue("$orientation/$turn: ${misses.average()}", misses.average() < 1.5)
        }
    }

    @Test fun oneTapAlreadyFixesTheAim() {
        val guess = ThermalGeometry.guess(90, 0, Ix1Driver.SENSOR)
        val truth = guess.copy(rx = 0.1, ry = 0.1)
        val tap = taps(truth, 1, 0.0, 3)
        val (x, y) = ThermalGeometry.rayToThermal(ThermalGeometry.solve(tap, guess), tap[0].diopters).map(tap[0].rayX, tap[0].rayY)!!
        assertEquals(tap[0].thermalX, x, 0.5)
        assertEquals(tap[0].thermalY, y, 0.5)
    }

    @Test fun moduleBelowTheCameraSeesNearThingsHigher() {
        // Upright portrait on a rear sensor: the phone's bottom is +x in the sensor image, so "higher" is towards -x.
        val p = ThermalGeometry.guess(90, 0, Ix1Driver.SENSOR)
        val near = ThermalGeometry.rayToThermal(p, 2.0).map(0.0, 0.0)!!
        val far = ThermalGeometry.rayToThermal(p, 0.0).map(0.0, 0.0)!!
        assertEquals(80.0, far.first, 1e-6)
        assertTrue(near.first < far.first - 30)
    }

    @Test fun thermalOnlyFitsWholePictureForEveryTurn() {
        for (turn in 0..3) {
            val fit = ThermalGeometry.fit(16.0 / 9, turn, 1.0, Ix1Driver.SENSOR)
            assertEquals(80.0, fit.map(0.5, 0.5)!!.first, 1e-6)
            for ((x, y) in listOf(0.0 to 0.0, 160.0 to 0.0, 0.0 to 120.0, 160.0 to 120.0)) {
                val (u, v) = fit.inverse().map(x, y)!!
                assertTrue("$turn $u $v", u in -1e-6..1.000001 && v in -1e-6..1.000001)
            }
        }
        val quarter = ThermalGeometry.fit(16.0 / 9, 1, 1.0, Ix1Driver.SENSOR).inverse().map(0.0, 0.0)!!
        // The thermal corner (0,0) lands where VideoMath says a quarter turn puts it.
        assertEquals(0f to 0f, VideoMath.turned(0f, 1f, 1))
        assertTrue(quarter.second > 0.99)
    }

    @Test fun uprightMappingsAreInverse() {
        for (rot in listOf(0, 90, 180, 270)) {
            val (u, v) = VideoMath.uprightToSensor(0.2f, 0.7f, rot)
            val (x, y) = VideoMath.sensorToUpright(u, v, rot)
            assertEquals(0.2f, x, 1e-6f); assertEquals(0.7f, y, 1e-6f)
        }
    }

    @Test fun emissivityCorrection() {
        assertEquals(50.0, Heat.correct(50.0, 1.0, 20.0), 0.0)
        // A surface as warm as its surroundings reads true whatever it is made of.
        assertEquals(20.0, Heat.correct(20.0, 0.5, 20.0), 1e-6)
        // Hot metal reads low, so the correction raises it: ((353.15^4 - 0.3*293.15^4)/0.7)^0.25 = 371.54 K
        assertEquals(98.39, Heat.correct(80.0, 0.7, 20.0), 0.01)
        assertTrue(Heat.correct(-100.0, 0.1, 80.0).isNaN())
    }

    @Test fun hotBlobFindsTheCentre() {
        fun scene(cx: Double, cy: Double, r: Double) = ThermalImage(FloatArray(160 * 120) {
            if (kotlin.math.hypot(it % 160 + 0.5 - cx, it / 160 + 0.5 - cy) < r) 60f else 20f }, 160, 120)
        val b = scene(42.0, 77.0, 5.0).hotBlob() as ThermalImage.Blob.Found
        assertEquals(42.0, b.x, 0.3); assertEquals(77.0, b.y, 0.3)
        assertTrue(scene(1.0, 60.0, 5.0).hotBlob() is ThermalImage.Blob.Problem)
        assertTrue(scene(80.0, 60.0, 40.0).hotBlob() is ThermalImage.Blob.Problem)
        assertTrue(scene(80.0, 60.0, 0.0).hotBlob() is ThermalImage.Blob.Problem)
    }

    @Test fun ix1CommandsMatchTheRealCamera() {
        // The exact blocks that a real IX1 Go accepted.
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        assertEquals("1010a700000000000000000004000000c61d", hex(Ix1Protocol.command(0x10, 0xa7, 4)))
        assertEquals("10024300000000000000000000000000cfc8", hex(Ix1Protocol.command(0x02, 0x43, 0)))
    }

    @Test fun ix1FramesAreAssembledAndBrokenOnesDropped() {
        val a = Ix1Protocol.Assembler(160, 120)
        val size = 160 * 120 * 4 + 640
        fun send(bytes: Int, value: Int): ShortArray? {
            val b = java.nio.ByteBuffer.allocate(12 + bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put(0, 12).put(1, 0x8c.toByte())
            var i = 12 + 38400
            while (i < 12 + 76800 && i + 1 < 12 + bytes) { b.putShort(i, value.toShort()); i += 2 }
            assertNull(a.add(b))
            return a.add(java.nio.ByteBuffer.allocate(12).put(0, 12).put(1, 0x8e.toByte()))
        }
        assertNull("the first frame is garbage", send(size, 1))
        val ok = send(size, 18800)!!
        assertEquals(19200, ok.size)
        assertTrue(ok.all { it.toInt() == 18800 })
        assertEquals(20.6, 18800 / 64.0 - 273.15, 0.01)
        assertNull("short", send(size - 100, 1))
        assertNull("long", send(size + 5108, 1))
        assertNotNull(send(size, 2))
    }

    @Test fun movingTheOverlayByHandFollowsTheFingers() {
        for (turn in 0..3) for (diopters in listOf(0.3, 2.0)) {
            val p = ThermalGeometry.guess(90, turn, Ix1Driver.SENSOR)
            val from = 0.1 to -0.05; val to = 0.16 to 0.02
            val q = ThermalGeometry.nudge(p, diopters, from, to, 1.2, 0.1)
            val old = ThermalGeometry.rayToThermal(p, diopters); val new = ThermalGeometry.rayToThermal(q, diopters)
            val a = old.map(from.first, from.second)!!; val b = new.map(to.first, to.second)!!
            assertEquals(a.first, b.first, 0.01); assertEquals(a.second, b.second, 0.01)
            // A second object lands 1.2 times as far away, 0.1 rad further clockwise (y points down).
            val c = Math.cos(0.1) * 1.2; val s = Math.sin(0.1) * 1.2
            val dx = 0.05; val dy = 0.03
            val a2 = old.map(from.first + dx, from.second + dy)!!
            val b2 = new.map(to.first + dx * c - dy * s, to.second + dx * s + dy * c)!!
            assertEquals(a2.first, b2.first, 0.8); assertEquals(a2.second, b2.second, 0.8)
        }
    }

    @Test fun moveUpCloseLeavesFarMatchAlone() {
        val p = ThermalGeometry.guess(90, 0, Ix1Driver.SENSOR)
        val q = ThermalGeometry.nudge(p, 2.0, 0.0 to 0.0, 0.05 to 0.03, 1.0, 0.0)
        val a = ThermalGeometry.rayToThermal(p, 0.0).map(0.2, 0.1)!!; val b = ThermalGeometry.rayToThermal(q, 0.0).map(0.2, 0.1)!!
        assertEquals(a.first, b.first, 1e-6); assertEquals(a.second, b.second, 1e-6)
    }

    @Test fun laserUsesTheMiddleAndSkipsBadZones() {
        val z = FloatArray(64) { 9999f }
        for (y in 2..5) for (x in 2..5) z[y * 8 + x] = 1200f
        z[2 * 8 + 2] = 0f
        assertEquals(1200f, ZoneField.middle(z)!!, 0f)
        assertEquals(null, ZoneField.middle(FloatArray(64)))
        assertEquals(null, ZoneField.middle(FloatArray(0)))
    }

    @Test fun laserGridDropsStrayZonesButKeepsObjects() {
        val mm = FloatArray(64) { 1600f }
        mm[27] = 2600f; mm[3] = 0f // strays
        for (y in 5..7) for (x in 0..2) mm[y * 8 + x] = 500f // a knee
        val f = ZoneField.of(mm)!!
        assertEquals(0.625f, f.diopters[27], 1e-4f); assertEquals(0.625f, f.diopters[3], 1e-4f)
        assertEquals(2f, f.diopters[56], 1e-4f)
        assertEquals(null, ZoneField.of(FloatArray(64) { 40f }))
    }

    @Test fun overlayMapsThereAndBackAcrossDistances() {
        val rays = Mat3.of(0.69, 0.0, 0.5, 0.0, 0.69 * 16 / 9, 0.5, 0.0, 0.0, 1.0).inverse()
        val pose = ThermalGeometry.guess(90, 0, Ix1Driver.SENSOR).copy(rx = 0.01, ry = -0.03, rz = 0.02)
        val far = ThermalGeometry.rayToThermal(pose, 0.0) * rays
        for (field in listOf(null, ZoneField(FloatArray(64) { 0.5f + 0.1f * (it / 8) + 0.03f * (it % 8) }))) {
            val o = Overlay(far, ThermalGeometry.shift(pose), rays, field, if (field == null) 0.8 else 0.1)
            for (x in listOf(20.0, 80.0, 140.0)) for (y in listOf(20.0, 60.0, 100.0)) {
                val (u, v) = o.unmap(x, y)!!; val (a, b) = o.map(u, v)!!
                assertEquals(x, a, 0.3); assertEquals(y, b, 0.3)
            }
        }
        // With one distance it has to be what a plain homography gives.
        val (a, b) = Overlay(far, ThermalGeometry.shift(pose), rays, null, 0.8).map(0.4, 0.6)!!
        val (c, d) = (ThermalGeometry.rayToThermal(pose, 0.8) * rays).map(0.4, 0.6)!!
        assertEquals(c, a, 1e-6); assertEquals(d, b, 1e-6)
    }

    @Test fun everyDriverIsAnnouncedToAndroid() {
        val xml = java.io.File("src/main/res/xml/usb_devices.xml").readText()
        val listed = Regex("""vendor-id="(\d+)" product-id="(\d+)"""").findAll(xml).map { UsbId(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.toSet()
        assertEquals(UsbCameras.drivers.flatMap { it.usbIds }.toSet(), listed)
        assertEquals("ids are unique", UsbCameras.drivers.size, UsbCameras.drivers.map { it.id }.toSet().size)
    }

    @Test fun poseSurvivesSaving() {
        val p = ThermalGeometry.guess(90, 1, ThermalSensor(256, 192, 340.0)).copy(rx = 0.1, auto = true)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals(p, json.decodeFromString(ThermalPose.serializer(), json.encodeToString(ThermalPose.serializer(), p)))
        assertEquals(340.0, p.focal, 0.0)
    }

    @Test fun geometryFollowsTheSensor() {
        val sensor = ThermalSensor(256, 192, 340.0)
        val p = ThermalGeometry.guess(90, 0, sensor)
        assertEquals(128.0 to 96.0, ThermalGeometry.rayToThermal(p, 0.0).map(0.0, 0.0))
        val fit = ThermalGeometry.fit(16.0 / 9, 0, 1.0, sensor)
        val (u, v) = fit.inverse().map(256.0, 192.0)!!
        assertTrue(u <= 1.000001 && v <= 1.000001 && maxOf(u, v) > 0.999)
    }

    @Test fun `the way from sensor to view undoes the way back`() {
        for (front in listOf(false, true)) for (sensor in listOf(90, 270)) for (display in listOf(0, 90, 180, 270)) {
            val (u, v) = VideoMath.viewToSensor(0.2f, 0.7f, sensor, display, front)
            val (x, y) = VideoMath.sensorToView(u, v, sensor, display, front)
            assertEquals(0.2f, x, 1e-5f); assertEquals(0.7f, y, 1e-5f)
        }
    }
}
