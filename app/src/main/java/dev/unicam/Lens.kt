package dev.unicam

import dev.unicam.thermal.Mat3
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as CM
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.util.Range
import android.util.Size
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A choice in the lens picker: a camera as Android presents it, or one physical lens held fixed behind it. */
class Lens(val cameraId: String, val physicalId: String?, private val logical: CC, private val own: CC) {
    val key = "$cameraId/${physicalId ?: ""}"
    val front = logical.get(CC.LENS_FACING) == CM.LENS_FACING_FRONT
    val equivalentMm: Int? = run {
        val f = own.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val s = own.get(CC.SENSOR_INFO_PHYSICAL_SIZE)
        if (f == null || s == null) null else (f * 43.27f / hypot(s.width, s.height)).roundToInt()
    }
    val sensorOrientation: Int get() = logical.get(CC.SENSOR_ORIENTATION) ?: 90
    val activeArray get() = logical.get(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!

    /**
     * Camera matrix for a video frame of this [aspect], in units of the frame's width and height. Video uses the full
     * width of the sensor and a centred band of its height.
     */
    fun intrinsics(aspect: Double, zoom: Double): Mat3 {
        val a = own.get(CC.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE) ?: own.get(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        val w = a.width().toDouble(); val h = w / aspect
        val k = own.get(CC.LENS_INTRINSIC_CALIBRATION)?.takeIf { it.size >= 4 && it[0] > 0 }
        val mm = own.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5f
        val sensor = own.get(CC.SENSOR_INFO_PHYSICAL_SIZE)
        val fx = k?.get(0)?.toDouble() ?: (mm / (sensor?.width ?: 7f) * w)
        val fy = k?.get(1)?.toDouble() ?: fx
        val cx = ((k?.get(2)?.toDouble() ?: (w / 2)) / w - 0.5) * zoom + 0.5
        val cy = ((k?.get(3)?.toDouble() ?: (a.height() / 2.0)) - a.height() / 2.0) / h * zoom + 0.5
        return Mat3.of(fx / w * zoom, 0.0, cx, 0.0, fy / h * zoom, cy, 0.0, 0.0, 1.0)
    }

    private val capabilities = logical.get(CC.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
    private val requestKeys: Set<CaptureRequest.Key<*>> = logical.availableCaptureRequestKeys.toSet()
    fun has(key: CaptureRequest.Key<*>) = key in requestKeys
    val hasLaser get() = has(CameraEngine.LASER_ON)
    fun has(name: String) = requestKeys.any { it.name == name }

    val manualSensor = CM.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities
    val manualColor = CM.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capabilities
    val isoRange: Range<Int> = own.get(CC.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)
    val shutterRange: Range<Long> = own.get(CC.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 33_000_000L)
    val evRange: Range<Int> = logical.get(CC.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = logical.get(CC.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    private val priorityModes = logical.get(CC.CONTROL_AE_AVAILABLE_PRIORITY_MODES).orEmpty()
    private val aeModes = logical.get(CC.CONTROL_AE_AVAILABLE_MODES).orEmpty()
    val exposures: List<Exposure> = Exposure.entries.filter {
        when (it) {
            Exposure.AUTO -> true
            Exposure.SHUTTER -> CM.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY in priorityModes
            Exposure.ISO -> CM.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY in priorityModes
            Exposure.MANUAL -> manualSensor
            Exposure.LOW_LIGHT -> CM.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY in aeModes
        }
    }

    val nativeKelvin: Range<Int>? = logical.get(CC.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE)
        ?.takeIf { has(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE) }
    val canSetKelvin = nativeKelvin != null || manualColor
    val awbModes = logical.get(CC.CONTROL_AWB_AVAILABLE_MODES).orEmpty().filter { it != CM.CONTROL_AWB_MODE_OFF }

    val afModes = logical.get(CC.CONTROL_AF_AVAILABLE_MODES).orEmpty()
    /** Closest focus in diopters; 0 means the lens cannot move. */
    val nearestFocus: Float = own.get(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val maxAfRegions = logical.get(CC.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions = logical.get(CC.CONTROL_MAX_REGIONS_AE) ?: 0

    val zoomRange: Range<Float> = if (physicalId != null) Range(1f, 1f) else logical.get(CC.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    val hasTorch = logical.get(CC.FLASH_INFO_AVAILABLE) == true
    val torchMax = logical.get(CC.FLASH_TORCH_STRENGTH_MAX_LEVEL) ?: 1
    val torchDefault = logical.get(CC.FLASH_TORCH_STRENGTH_DEFAULT_LEVEL) ?: 1

    private val eis = logical.get(CC.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES).orEmpty()
    private val ois = own.get(CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION).orEmpty()
    val hasOis = CM.LENS_OPTICAL_STABILIZATION_MODE_ON in ois
    val stabilizations = Stabilization.entries.filter {
        when (it) {
            Stabilization.OFF -> true
            Stabilization.OPTICAL -> hasOis
            Stabilization.STANDARD -> CM.CONTROL_VIDEO_STABILIZATION_MODE_ON in eis
            Stabilization.STRONG -> CM.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in eis
        }
    }

    val noiseModes = logical.get(CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES).orEmpty()
    val edgeModes = logical.get(CC.EDGE_AVAILABLE_EDGE_MODES).orEmpty()
    val hotPixelModes = logical.get(CC.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES).orEmpty()
    val shadingModes = logical.get(CC.SHADING_AVAILABLE_MODES).orEmpty()
    val aberrationModes = logical.get(CC.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES).orEmpty()
    val distortionModes = logical.get(CC.DISTORTION_CORRECTION_AVAILABLE_MODES).orEmpty()
    val antibandingModes = logical.get(CC.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES).orEmpty()
    private val toneModes = logical.get(CC.TONEMAP_AVAILABLE_TONE_MAP_MODES).orEmpty()
    val tonePoints = logical.get(CC.TONEMAP_MAX_CURVE_POINTS) ?: 0
    val tones = Tone.entries.filter {
        when (it) {
            Tone.AUTO -> true
            Tone.REC709, Tone.SRGB -> CM.TONEMAP_MODE_PRESET_CURVE in toneModes
            Tone.GAMMA -> CM.TONEMAP_MODE_GAMMA_VALUE in toneModes
            Tone.FLAT -> CM.TONEMAP_MODE_CONTRAST_CURVE in toneModes && tonePoints >= 16
        }
    }

    val hdr: Boolean = CM.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in capabilities &&
        logical.get(CC.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true
    private val useCases = logical.get(CC.SCALER_AVAILABLE_STREAM_USE_CASES) ?: longArrayOf()
    fun hasUseCase(u: Long) = u in useCases

    private val fpsRanges = logical.get(CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
    private val streams = own.get(CC.SCALER_STREAM_CONFIGURATION_MAP)
    val sizes: List<Size> = streams?.getOutputSizes(MediaCodec::class.java).orEmpty()
        .filter { it.height >= 720 && (is16x9(it) || it.width * 3 == it.height * 4) }
        .filter { s -> Codec.entries.any { VideoSpec.supports(it, s.width, s.height, 24) } }
        .sortedWith(compareByDescending<Size> { is16x9(it) }.thenByDescending { it.width })

    fun previewSize(video: Size) = if (is16x9(video)) Size(1920, 1080) else Size(1440, 1080)

    /** A fixed range where there is one, so the frame rate does not sag in low light. */
    fun fpsRange(fps: Int): Range<Int>? = fpsRanges.filter { it.upper == fps }.maxByOrNull { it.lower }

    fun rates(size: Size): List<Int> = listOf(24, 25, 30, 48, 50, 60).filter { fps ->
        fpsRange(fps) != null && size in sizes &&
            streams!!.getOutputMinFrameDuration(MediaCodec::class.java, size) <= 1_000_000_000L / fps * 101 / 100
    }

    /** Photos use the whole sensor, at the size the camera makes without special modes. */
    val photoSize: Size? = streams?.getOutputSizes(ImageFormat.JPEG).orEmpty().let { all ->
        all.filter { it.width * 3 == it.height * 4 }.ifEmpty { all.toList() }.maxByOrNull { it.width.toLong() * it.height }
    }
    /** Lets the frame rate sag, so that photos in dim light can be exposed for longer. */
    val photoFps: Range<Int>? = fpsRanges.filter { it.upper == 30 }.minByOrNull { it.lower }

    /** Size of the picture the viewfinder frames. */
    fun frame(s: Settings, combined: Boolean): Size = photoSize?.takeIf { s.photoMode && !combined } ?: Size(s.width, s.height)

    val label: String get() {
        val mm = equivalentMm?.let { "$it mm" } ?: cameraId
        return when {
            physicalId != null -> "$mm only"
            front -> "Front $mm"
            logical.physicalCameraIds.isNotEmpty() -> "Rear auto"
            else -> "Rear $mm"
        }
    }

    /** Makes [s] something this lens can actually do. */
    fun fit(s: Settings): Settings {
        val size = sizes.firstOrNull { it.width == s.width && it.height == s.height }
            ?: sizes.firstOrNull { it.height <= s.height } ?: sizes.firstOrNull() ?: Size(1920, 1080)
        val rates = rates(size)
        val fps = if (s.fps in rates) s.fps else rates.minByOrNull { kotlin.math.abs(it - s.fps) } ?: 30
        val wantHdr = s.hdr && hdr
        fun ok(c: Codec) = VideoSpec.supports(c, size.width, size.height, fps) && (!wantHdr || VideoSpec.supportsHdr(c))
        val codec = if (ok(s.codec)) s.codec else Codec.entries.firstOrNull(::ok) ?: Codec.HEVC
        return s.copy(
            lensKey = key, width = size.width, height = size.height, fps = fps, codec = codec,
            hdr = wantHdr && VideoSpec.supportsHdr(codec),
            bitrateMbps = s.bitrateMbps.coerceAtMost(VideoSpec.maxBitrateMbps(codec)),
            stabilization = if (s.stabilization in stabilizations) s.stabilization else stabilizations.last { it <= s.stabilization },
            zoom = s.zoom.coerceIn(zoomRange.lower, zoomRange.upper),
            exposure = if (s.exposure in exposures) s.exposure else Exposure.AUTO,
            iso = s.iso.coerceIn(isoRange.lower, isoRange.upper),
            shutterNs = s.shutterNs.coerceIn(shutterRange.lower, minOf(shutterRange.upper, 1_000_000_000L / fps)),
            ev = s.ev.coerceIn(evRange.lower, evRange.upper),
            manualWb = s.manualWb && canSetKelvin,
            kelvin = nativeKelvin?.let { s.kelvin.coerceIn(it.lower, it.upper) } ?: s.kelvin.coerceIn(2000, 10000),
            manualFocus = s.manualFocus && manualSensor && nearestFocus > 0,
            focusDiopters = s.focusDiopters.coerceIn(0f, nearestFocus),
            torch = s.torch && hasTorch,
            tone = if (s.tone in tones) s.tone else Tone.AUTO,
        )
    }

    companion object {
        private fun is16x9(s: Size) = s.width * 9 == s.height * 16
        private fun IntArray?.orEmpty() = this ?: intArrayOf()

        fun all(cm: CameraManager): List<Lens> {
            val ids = cm.cameraIdList.toList()
            val out = mutableListOf<Lens>()
            for (id in ids) {
                val c = cm.getCameraCharacteristics(id)
                if (CM.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in c.get(CC.REQUEST_AVAILABLE_CAPABILITIES).orEmpty()) continue
                out += Lens(id, null, c, c)
                if (c.physicalCameraIds.size > 1) c.physicalCameraIds.filter { it !in ids }.mapNotNullTo(out) { p ->
                    runCatching { Lens(id, p, c, cm.getCameraCharacteristics(p)) }.getOrNull()
                }
            }
            return out.filter { it.sizes.isNotEmpty() }.sortedWith(compareBy({ it.front }, { it.physicalId != null }, { it.equivalentMm }))
        }
    }
}
