package dev.miccam

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeoutException

/** The IX1 Go's wire format. Worked out by github.com/js-lm/ix1usb (MIT) and checked against a real IX1 Go. */
object Ix1Protocol {
    const val VENDOR = 0x3474
    const val PRODUCT = 0x1200

    fun crc16(b: ByteArray, n: Int): Int {
        var crc = 0
        for (i in 0 until n) {
            crc = crc xor ((b[i].toInt() and 255) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1 xor 0x1021) and 0xffff else crc shl 1 and 0xffff }
        }
        return crc
    }

    fun command(group: Int, id: Int, replyBytes: Int): ByteArray {
        val b = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0x10).put(group.toByte()).put(id.toByte()).putInt(12, replyBytes)
        b.putShort(16, crc16(b.array(), 16).toShort())
        return b.array()
    }

    /** Joins USB transfers into frames: a preview picture, then a uint16 temperature per pixel, then info lines. */
    class Assembler(private val w: Int, private val h: Int) {
        private val frame = ByteArray(w * h * 4 + w * 4)
        private var len = 0
        private var garbage = 1 // The first frame after starting is uninitialised.

        /** Takes one transfer and returns the raw temperatures when it completes a frame. */
        fun add(data: ByteBuffer): ShortArray? {
            val n = data.remaining()
            if (n < 2) return null
            val head = data.get(data.position()).toInt() and 255
            val end = data.get(data.position() + 1).toInt() and 2 != 0
            if (head !in 2..n) return null
            val payload = n - head
            if (len + payload <= frame.size) { data.position(data.position() + head); data.get(frame, len, payload) }
            len += payload
            if (!end) return null
            val whole = len == frame.size
            len = 0
            if (!whole || garbage-- > 0) return null
            return ShortArray(w * h).also { ByteBuffer.wrap(frame, w * h * 2, w * h * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        }
    }
}

/** An open connection to the module. [readFrame] belongs to one thread; [calibrate] may be called from another. */
class Ix1(usb: UsbManager, device: UsbDevice) : AutoCloseable {
    private val conn: UsbDeviceConnection = usb.openDevice(device) ?: throw IOException("Android would not open the thermal camera")
    private val streamOff: UsbInterface
    private val streamOn: UsbInterface
    private val requests = mutableListOf<UsbRequest>()
    private val assembler: Ix1Protocol.Assembler

    init {
        try {
            val all = (0 until device.interfaceCount).map(device::getInterface)
            val control = all.first { it.id == 0 }
            streamOff = all.first { it.id == 1 && it.alternateSetting == 0 }
            streamOn = all.first { it.id == 1 && it.alternateSetting == 1 }
            check(conn.claimInterface(control, true) && conn.claimInterface(streamOff, true)) { "another app is using the thermal camera" }
            conn.setInterface(streamOff) // Ends any stream an earlier session left running.
            val size = ByteBuffer.wrap(read(0xa7, 4)).order(ByteOrder.LITTLE_ENDIAN)
            val w = size.short.toInt(); val h = size.short.toInt()
            // Alignment and drawing are built around this sensor.
            check(w == ThermalGeometry.W && h == ThermalGeometry.H) { "this model's $w×$h sensor is not supported" }
            assembler = Ix1Protocol.Assembler(w, h)
            check(conn.setInterface(streamOn)) { "the stream would not start" }
            val begin = conn.controlTransfer(0x40, 0xEE, INFRARED_ONLY, 1, null, 0, 1000)
            check(begin >= 0) { "the stream would not start" }
            val input = (0 until streamOn.endpointCount).map(streamOn::getEndpoint).first { it.direction == UsbConstants.USB_DIR_IN }
            repeat(4) {
                val r = UsbRequest()
                check(r.initialize(conn, input)) { "no data channel" }
                requests += r
                submit(r)
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun submit(r: UsbRequest) {
        val b = (r.clientData as ByteBuffer?) ?: ByteBuffer.allocateDirect(TRANSFER).also { r.clientData = it }
        b.clear()
        if (!r.queue(b)) throw IOException("The thermal camera was disconnected")
    }

    /** Blocks for the next frame's raw temperatures. The very first can take a couple of seconds. */
    fun readFrame(): ShortArray {
        while (true) {
            val r = try { conn.requestWait(4000) } catch (_: TimeoutException) { throw IOException("The thermal camera stopped sending") }
                ?: throw IOException("The thermal camera was disconnected")
            val b = r.clientData as ByteBuffer
            b.flip()
            val frame = assembler.add(b)
            submit(r)
            if (frame != null) return frame
        }
    }

    private fun status(): Int {
        val b = ByteArray(1)
        return if (conn.controlTransfer(0xC1, 0x22, 0, 0, b, 1, 1000) == 1) b[0].toInt() else -1
    }

    @Synchronized private fun run(command: ByteArray) {
        if (conn.controlTransfer(0x41, 0x20, 0, 0, command, command.size, 1000) != command.size) throw IOException("The thermal camera did not accept a command")
        val deadline = System.nanoTime() + 3_000_000_000
        while (true) when (val s = status()) {
            2, 3 -> return
            1 -> if (System.nanoTime() > deadline) throw IOException("The thermal camera did not answer") else Thread.sleep(3)
            else -> throw IOException("The thermal camera refused a command ($s)")
        }
    }

    @Synchronized private fun read(id: Int, n: Int): ByteArray {
        run(Ix1Protocol.command(0x10, id, n))
        val b = ByteArray(n)
        if (conn.controlTransfer(0xC1, 0x21, 0, 0, b, n, 1000) != n) throw IOException("The thermal camera did not answer")
        return b
    }

    /** Closes the shutter for a moment and zeroes the sensor against it. Audible, and the picture freezes for ~0.7 s. */
    fun calibrate() = run(Ix1Protocol.command(0x02, 0x43, 0))

    override fun close() {
        // Turning the stream off also cancels the requests still waiting.
        runCatching { conn.setInterface(streamOff) }
        requests.forEach { runCatching { it.close() } }
        conn.close()
    }

    private companion object {
        const val INFRARED_ONLY = 1
        const val TRANSFER = 128 * 1024
    }
}
