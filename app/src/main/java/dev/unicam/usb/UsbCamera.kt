package dev.unicam.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import kotlinx.serialization.Serializable

/** Every USB camera the app knows. A new one needs a driver here and its ids in res/xml/usb_devices.xml. */
object UsbCameras {
    val drivers: List<UsbCameraDriver> = listOf(Ix1Driver)
}

data class UsbId(val vendor: Int, val product: Int)

/** Knows one kind of camera: how to recognise it and how to talk to it. */
interface UsbCameraDriver {
    /** Saved with the user's alignments, so it must never change. */
    val id: String
    val name: String
    val usbIds: List<UsbId>
    /** Drivers for a whole device class can look at the interfaces instead of the ids. */
    fun matches(d: UsbDevice) = UsbId(d.vendorId, d.productId) in usbIds
    /** Connects and starts the stream. Throws with a message fit for the user if it cannot. */
    fun open(usb: UsbManager, device: UsbDevice): UsbCamera
}

/** An open camera. What it delivers depends on its kind. */
sealed interface UsbCamera : AutoCloseable

/** A camera that measures a temperature for every pixel. */
interface ThermalCamera : UsbCamera {
    val sensor: ThermalSensor
    /** Coldest and hottest it can measure, in °C. */
    val range: ClosedFloatingPointRange<Float>
    /** Null if it has none, or looks after it by itself. */
    val shutter: Shutter?
    /** Blocks for the next frame: one unsigned 16-bit reading per pixel, row by row. Always called from the same thread. */
    fun readFrame(): ShortArray
    /** What a reading means, taking the surface for a perfect emitter. */
    fun celsius(raw: Int): Double
}

/** Size in pixels, and focal length also in pixels. */
@Serializable
data class ThermalSensor(val width: Int, val height: Int, val focal: Double) {
    val pixels get() = width * height
    /** How much finer than 160 pixels across, which the matching was tuned on. */
    val scale get() = width / 160.0
}

/** A shutter that the app has to work, because the readings drift. */
interface Shutter {
    /** When to close it, in seconds after starting, and how often from then on. */
    val warmUpSec: List<Int>
    val steadySec: Int
    /** Blocks until done. Called from another thread than the frames. */
    fun calibrate()
}
