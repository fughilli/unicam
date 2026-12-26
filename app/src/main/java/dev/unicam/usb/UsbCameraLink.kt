package dev.unicam.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/** Finds a supported USB camera, asks for permission, and keeps one connection running while active. Use from the main thread. */
class UsbCameraLink(private val context: Context, private val drivers: List<UsbCameraDriver>, private val user: User) {
    interface User {
        /** On the main thread. */
        fun onStarting(driver: UsbCameraDriver)
        /** On the main thread, when the camera went away or was let go. [message] is for the user, if there is something to say. */
        fun onStopped(message: String?)
        /** On the camera's own thread. Reads frames until [running] says no; the camera is closed afterwards. */
        fun stream(driver: UsbCameraDriver, camera: UsbCamera, running: () -> Boolean)
    }

    private val usb = context.getSystemService(UsbManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var reader: Reader? = null
    /** Kept after stopping, so that a quick restart waits for it to let go of the device. */
    private var retired: Reader? = null
    private val refused = mutableSetOf<String>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> { d?.let { refused -= it.deviceName }; connect() }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (d != null && drivers.any { it.matches(d) } && reader.let { it == null || it.device.deviceName == d.deviceName }) drop(null)
                PERMISSION -> {
                    // Remembered so that saying no does not bring the question straight back.
                    if (d != null && !usb.hasPermission(d)) { refused += d.deviceName; drop("The USB camera needs permission. Tap Connect to allow it.") }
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

    private fun connect() {
        if (!active || reader != null) return
        val (d, driver) = usb.deviceList.values.firstNotNullOfOrNull { d -> drivers.firstOrNull { it.matches(d) }?.let { d to it } } ?: return
        if (!usb.hasPermission(d)) {
            if (d.deviceName in refused) return
            val ask = Intent(PERMISSION).setPackage(context.packageName)
            // Mutable, because Android adds the answer to it.
            usb.requestPermission(d, PendingIntent.getBroadcast(context, 0, ask, PendingIntent.FLAG_MUTABLE))
            return
        }
        user.onStarting(driver)
        reader = Reader(d, driver, retired).also { it.start() }
        retired = null
    }

    private fun drop(message: String?) {
        reader?.let { it.alive = false; it.interrupt(); retired = it }
        reader = null
        user.onStopped(message)
    }

    private inner class Reader(val device: UsbDevice, private val driver: UsbCameraDriver, private var previous: Reader?) : Thread("usb-camera") {
        @Volatile var alive = true

        override fun run() {
            var camera: UsbCamera? = null
            try {
                previous?.join(5000)
                previous = null
                if (!alive) return
                camera = driver.open(usb, device)
                user.stream(driver, camera) { alive }
            } catch (e: Exception) {
                Log.w(TAG, driver.name, e)
                if (alive) main.post {
                    if (reader === this) {
                        drop(e.message)
                        // Covers a hiccup; if it was unplugged there is nothing to find.
                        main.postDelayed({ connect() }, 1500)
                    }
                }
            } finally {
                alive = false
                camera?.close()
            }
        }
    }

    private companion object {
        const val TAG = "UniCam.Usb"
        const val PERMISSION = "dev.unicam.USB_PERMISSION"
    }
}
