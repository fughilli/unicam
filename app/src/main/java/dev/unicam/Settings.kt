package dev.unicam

import android.content.Context
import dev.unicam.thermal.Palette
import dev.unicam.thermal.ThermalMode
import dev.unicam.thermal.ThermalPose
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class Codec(val label: String, val mime: String) {
    HEVC("HEVC", "video/hevc"),
    AVC("H.264", "video/avc"),
    AV1("AV1", "video/av01"),
}

enum class Exposure(val label: String) {
    AUTO("Auto"), SHUTTER("Shutter priority"), ISO("ISO priority"), MANUAL("Manual"), LOW_LIGHT("Low-light boost")
}

enum class Stabilization(val label: String) {
    OFF("Off"), OPTICAL("Optical only"), STANDARD("Standard"), STRONG("Strong")
}

enum class Tone(val label: String) {
    AUTO("Auto"), REC709("Rec.709"), SRGB("sRGB"), GAMMA("Gamma"), FLAT("Flat / log")
}

/** ISP mode fields hold a Camera2 constant; null leaves the recording template's own choice. */
@Serializable
data class Settings(
    // Changing any of these rebuilds the capture session.
    val lensKey: String? = null,
    val width: Int = 3840,
    val height: Int = 2160,
    val fps: Int = 30,
    val codec: Codec = Codec.HEVC,
    val hdr: Boolean = false,
    val bitrateMbps: Int = 0, // 0 = automatic
    val stabilization: Stabilization = Stabilization.STANDARD,

    // These apply live, including while recording.
    val zoom: Float = 1f,
    val exposure: Exposure = Exposure.AUTO,
    val iso: Int = 200,
    val shutterNs: Long = 1_000_000_000L / 60,
    val ev: Int = 0,
    val aeLock: Boolean = false,
    val awbMode: Int = 1, // CONTROL_AWB_MODE_AUTO
    val manualWb: Boolean = false,
    val kelvin: Int = 5000,
    val tint: Int = 0,
    val awbLock: Boolean = false,
    val manualFocus: Boolean = false,
    val focusDiopters: Float = 0f,
    val torch: Boolean = false,
    val torchLevel: Int = 0, // 0 = device default
    val antibanding: Int? = null,
    val noiseReduction: Int? = null,
    val edge: Int? = null,
    val hotPixel: Int? = null,
    val shading: Int? = null,
    val aberration: Int? = null,
    val distortion: Int? = null,
    val tone: Tone = Tone.AUTO,
    val gamma: Float = 2.2f,
    val flatness: Float = 0.5f,

    val micKey: String? = null,
    val audioSource: Int? = null, // null = pick by device
    val gainDb: Float = 0f,
    /** Per microphone: how late its audio arrives, in ms. */
    val micDelayMs: Map<String, Int> = emptyMap(),

    // USB thermal camera
    val thermalMode: ThermalMode = ThermalMode.OVERLAY,
    val thermalOpacity: Float = 0.6f,
    val palette: Palette = Palette.IRON,
    /** Fixed colour range, or one that follows the scene. */
    val thermalLock: Boolean = false,
    val thermalLow: Float = 15f,
    val thermalHigh: Float = 40f,
    val showExtremes: Boolean = true,
    val fahrenheit: Boolean = java.util.Locale.getDefault().country == "US",
    val emissivity: Float = 1f,
    val reflectedC: Float = 20f,
    val thermalAutoCalibrate: Boolean = true,
    /** Save every pixel's temperature beside each photo. */
    val thermalCsv: Boolean = true,
    /** Metres; 0 follows the phone camera's focus. */
    val thermalDistance: Float = 0f,
    /** How each USB camera sits relative to each phone lens. Thermal makes the keys. */
    val thermalPoses: Map<String, ThermalPose> = emptyMap(),

    val grid: Boolean = true,
    val level: Boolean = true,
    /** Shows what the laser rangefinder reports, on the screen only. */
    val depthMap: Boolean = false,
    val timerSec: Int = 0,
    /** Only the record row and mic level show, to leave room for the picture. */
    val controlsHidden: Boolean = false,
    /** The big button takes photos instead of recording. */
    val photoMode: Boolean = false,
) {
    fun delayFor(key: String?) = micDelayMs[key ?: BUILT_IN] ?: 0
    fun autoBitrateMbps(): Int = VideoMath.autoBitrateMbps(width, height, fps, codec, hdr)
    fun effectiveBitrateMbps() = if (bitrateMbps > 0) bitrateMbps else autoBitrateMbps()

    /** What the camera should use while pictures are combined: stabilization would shift one picture against the other. */
    fun forThermal() = copy(hdr = false, stabilization = Stabilization.OFF)

    /** Photos are single 8-bit frames, for which moving the crop around makes no sense. */
    fun forPhoto() = copy(hdr = false, fps = 30, stabilization = minOf(stabilization, Stabilization.OPTICAL))

    companion object { const val BUILT_IN = "default" }
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    fun load(): Settings =
        prefs.getString("v1", null)?.let { runCatching { json.decodeFromString<Settings>(it) }.getOrNull() }
            // Never come back to a surprise light, or to exposure frozen for a different scene.
            ?.copy(torch = false, aeLock = false, awbLock = false, zoom = 1f)
            ?: Settings()

    fun save(s: Settings) = prefs.edit().putString("v1", json.encodeToString(Settings.serializer(), s)).apply()
}
