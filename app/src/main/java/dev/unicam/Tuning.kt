package dev.unicam

import android.hardware.camera2.CameraMetadata as CM
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureRequest as CR
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.TonemapCurve
import android.util.Range

/** Translates [Settings] into a capture request. Keys the camera does not list are never sent. */
class Tuning(private val lens: Lens, private val b: CaptureRequest.Builder) {
    private fun <T> set(key: CR.Key<T>, value: T) { if (lens.has(key)) b.set(key, value) }

    fun apply(s: Settings, focus: MeteringRectangle?, sensorTransform: ColorSpaceTransform?) {
        set(CR.CONTROL_MODE, CM.CONTROL_MODE_AUTO)
        lens.fpsRange(s.fps)?.let { set(CR.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (lens.zoomRange.upper > lens.zoomRange.lower) set(CR.CONTROL_ZOOM_RATIO, s.zoom)
        stabilization(s)
        exposure(s)
        focus(s, focus)
        whiteBalance(s, sensorTransform)

        s.antibanding?.takeIf { it in lens.antibandingModes }?.let { set(CR.CONTROL_AE_ANTIBANDING_MODE, it) }
        s.noiseReduction?.takeIf { it in lens.noiseModes }?.let { set(CR.NOISE_REDUCTION_MODE, it) }
        s.edge?.takeIf { it in lens.edgeModes }?.let { set(CR.EDGE_MODE, it) }
        s.hotPixel?.takeIf { it in lens.hotPixelModes }?.let { set(CR.HOT_PIXEL_MODE, it) }
        s.shading?.takeIf { it in lens.shadingModes }?.let { set(CR.SHADING_MODE, it) }
        s.aberration?.takeIf { it in lens.aberrationModes }?.let { set(CR.COLOR_CORRECTION_ABERRATION_MODE, it) }
        s.distortion?.takeIf { it in lens.distortionModes }?.let { set(CR.DISTORTION_CORRECTION_MODE, it) }
        // HLG has a tone curve of its own, which a custom one would break.
        if (!s.hdr) tone(s)

        if (lens.hasTorch) {
            set(CR.FLASH_MODE, if (s.torch) CM.FLASH_MODE_TORCH else CM.FLASH_MODE_OFF)
            if (s.torch && lens.torchMax > 1)
                set(CR.FLASH_STRENGTH_LEVEL, (if (s.torchLevel > 0) s.torchLevel else lens.torchDefault).coerceIn(1, lens.torchMax))
        }
    }

    fun stabilization(s: Settings) {
        val (eis, ois) = when (s.stabilization) {
            Stabilization.OFF -> CM.CONTROL_VIDEO_STABILIZATION_MODE_OFF to false
            Stabilization.OPTICAL -> CM.CONTROL_VIDEO_STABILIZATION_MODE_OFF to true
            Stabilization.STANDARD -> CM.CONTROL_VIDEO_STABILIZATION_MODE_ON to true
            Stabilization.STRONG -> CM.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION to true
        }
        set(CR.CONTROL_VIDEO_STABILIZATION_MODE, eis)
        if (lens.hasOis) set(CR.LENS_OPTICAL_STABILIZATION_MODE,
            if (ois) CM.LENS_OPTICAL_STABILIZATION_MODE_ON else CM.LENS_OPTICAL_STABILIZATION_MODE_OFF)
    }

    private fun exposure(s: Settings) {
        val frameNs = 1_000_000_000L / s.fps
        set(CR.CONTROL_AE_MODE, when (s.exposure) {
            Exposure.MANUAL -> CM.CONTROL_AE_MODE_OFF
            Exposure.LOW_LIGHT -> CM.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY
            else -> CM.CONTROL_AE_MODE_ON
        })
        set(CR.CONTROL_AE_PRIORITY_MODE, when (s.exposure) {
            Exposure.SHUTTER -> CM.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY
            Exposure.ISO -> CM.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY
            else -> CM.CONTROL_AE_PRIORITY_MODE_OFF
        })
        if (s.exposure == Exposure.MANUAL || s.exposure == Exposure.SHUTTER) set(CR.SENSOR_EXPOSURE_TIME, s.shutterNs)
        if (s.exposure == Exposure.MANUAL || s.exposure == Exposure.ISO) set(CR.SENSOR_SENSITIVITY, s.iso)
        if (s.exposure == Exposure.MANUAL) set(CR.SENSOR_FRAME_DURATION, frameNs) else {
            set(CR.CONTROL_AE_EXPOSURE_COMPENSATION, s.ev)
            set(CR.CONTROL_AE_LOCK, s.aeLock)
        }
        // Low-light boost needs room to lengthen the exposure.
        if (s.exposure == Exposure.LOW_LIGHT) lens.fpsRange(s.fps)?.let { set(CR.CONTROL_AE_TARGET_FPS_RANGE, Range(it.lower, it.upper)) }
    }

    private fun focus(s: Settings, region: MeteringRectangle?) {
        if (s.manualFocus) {
            set(CR.CONTROL_AF_MODE, CM.CONTROL_AF_MODE_OFF)
            set(CR.LENS_FOCUS_DISTANCE, s.focusDiopters)
        } else {
            val mode = if (region != null) CM.CONTROL_AF_MODE_AUTO else CM.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            if (mode in lens.afModes) set(CR.CONTROL_AF_MODE, mode)
        }
        if (region != null) {
            if (lens.maxAfRegions > 0 && !s.manualFocus) set(CR.CONTROL_AF_REGIONS, arrayOf(region))
            if (lens.maxAeRegions > 0) set(CR.CONTROL_AE_REGIONS, arrayOf(region))
        }
    }

    private fun whiteBalance(s: Settings, transform: ColorSpaceTransform?) {
        if (!s.manualWb) {
            if (s.awbMode in lens.awbModes) set(CR.CONTROL_AWB_MODE, s.awbMode)
            set(CR.CONTROL_AWB_LOCK, s.awbLock)
        } else if (lens.nativeKelvin != null) {
            set(CR.CONTROL_AWB_MODE, CM.CONTROL_AWB_MODE_OFF)
            set(CR.COLOR_CORRECTION_MODE, CM.COLOR_CORRECTION_MODE_CCT)
            set(CR.COLOR_CORRECTION_COLOR_TEMPERATURE, s.kelvin)
            set(CR.COLOR_CORRECTION_COLOR_TINT, s.tint)
        } else if (transform != null) {
            val g = VideoMath.gainsForKelvin(s.kelvin, s.tint)
            set(CR.CONTROL_AWB_MODE, CM.CONTROL_AWB_MODE_OFF)
            set(CR.COLOR_CORRECTION_MODE, CM.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            set(CR.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[1], g[2]))
            set(CR.COLOR_CORRECTION_TRANSFORM, transform)
        }
    }

    private fun tone(s: Settings) {
        when (s.tone) {
            Tone.AUTO -> Unit
            Tone.REC709, Tone.SRGB -> {
                set(CR.TONEMAP_MODE, CM.TONEMAP_MODE_PRESET_CURVE)
                set(CR.TONEMAP_PRESET_CURVE,
                    if (s.tone == Tone.SRGB) CM.TONEMAP_PRESET_CURVE_SRGB else CM.TONEMAP_PRESET_CURVE_REC709)
            }
            Tone.GAMMA -> {
                set(CR.TONEMAP_MODE, CM.TONEMAP_MODE_GAMMA_VALUE)
                set(CR.TONEMAP_GAMMA, s.gamma)
            }
            Tone.FLAT -> {
                val c = VideoMath.flatCurve(s.flatness, minOf(lens.tonePoints, 64))
                set(CR.TONEMAP_MODE, CM.TONEMAP_MODE_CONTRAST_CURVE)
                set(CR.TONEMAP_CURVE, TonemapCurve(c, c, c))
            }
        }
    }
}
