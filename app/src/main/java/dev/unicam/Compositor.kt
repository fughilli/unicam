package dev.unicam

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import dev.unicam.thermal.Palette
import dev.unicam.thermal.Thermal
import dev.unicam.thermal.ZoneField
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Combines each camera frame with the thermal picture and labels, and sends the result to the screen and the video
 * encoder. The camera writes only to [input]. All drawing happens on this object's own thread.
 */
class Compositor(private val frame: Size, private val thermal: Thermal, private val onError: (String) -> Unit) {
    private val thread = HandlerThread("compositor").apply { start() }
    private val handler = Handler(thread.looper)

    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var config: EGLConfig? = null
    private var context = EGL14.EGL_NO_CONTEXT
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val textures = IntArray(5) // camera, thermal, palette, labels, distances
    private var cameraTexture: SurfaceTexture? = null
    lateinit var input: Surface
        private set

    /** Frames taken before [sinceNs] are skipped: a clip's first frame has to be its keyframe. */
    private class Target(val surface: Surface, val sinceNs: Long = 0) { var egl: EGLSurface? = null; var misses = 0 }
    private var preview: Target? = null
    private var record: Target? = null
    private var photo: Pair<Int, (Bitmap?) -> Unit>? = null
    private var grab: ((FloatArray, Int, Int) -> Unit)? = null
    /** Clockwise turn from the sensor image to upright on this screen. */
    @Volatile var previewRotation = 90

    private var shown: Thermal.Picture? = null
    private var hudVersion = -1
    private var hudRotation = 90
    private var paletteShown: Palette? = null
    private var released = false

    init {
        var problem: Throwable? = null
        onThread { runCatching(::setUp).onFailure { problem = it } }
        problem?.let { release(); throw IllegalStateException("Graphics setup failed: ${it.message}", it) }
        check(::input.isInitialized) { "Graphics setup timed out" }
    }

    fun setPreview(s: Surface?) = onThread { preview?.let(::drop); preview = s?.let { Target(it) } }

    /** Returns once nothing more will be drawn to the previous target. */
    fun setRecord(s: Surface?) = onThread { record?.let(::drop); record = s?.let { Target(it, System.nanoTime()) } }

    /** Hands over the next frame, turned upright by [rotation], on the drawing thread. */
    fun takePhoto(rotation: Int, done: (Bitmap?) -> Unit) { handler.post { if (released) done(null) else photo = rotation to done } }

    /** Hands over the next frame's brightness (0..255) without heat or labels, small and in sensor orientation, on the drawing thread. */
    fun grabLuma(done: (FloatArray, Int, Int) -> Unit) { handler.post { if (!released) grab = done } }

    fun release() {
        onThread {
            if (released) return@onThread
            released = true
            photo?.second?.invoke(null); photo = null
            preview?.let(::drop); record?.let(::drop)
            preview = null; record = null
            if (::input.isInitialized) input.release()
            cameraTexture?.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idle)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        }
        thread.quitSafely()
    }

    private fun onThread(block: () -> Unit) {
        val done = CountDownLatch(1)
        if (handler.post { try { block() } finally { done.countDown() } }) done.await(2, TimeUnit.SECONDS)
    }

    private fun drop(t: Target) {
        EGL14.eglMakeCurrent(display, idle, idle, context)
        t.egl?.let { EGL14.eglDestroySurface(display, it) }
        t.egl = null
    }

    private fun setUp() {
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) { "no display" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val found = IntArray(1)
        EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE), 0, configs, 0, 1, found, 0)
        config = checkNotNull(configs[0].takeIf { found[0] > 0 }) { "no suitable mode" }
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, idle, idle, context)) { "no context" }

        program = glCreateProgram()
        for ((type, source) in listOf(GL_VERTEX_SHADER to VERTEX, GL_FRAGMENT_SHADER to FRAGMENT)) {
            val sh = glCreateShader(type)
            glShaderSource(sh, source)
            glCompileShader(sh)
            val ok = IntArray(1)
            glGetShaderiv(sh, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(sh) }
            glAttachShader(program, sh)
        }
        glLinkProgram(program)
        val ok = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { glGetProgramInfoLog(program) }
        glUseProgram(program)
        glGenTextures(5, textures, 0)
        for ((i, name) in listOf("camera", "heat", "palette", "labels", "distances").withIndex()) {
            val kind = if (i == 0) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GL_TEXTURE_2D
            glActiveTexture(GL_TEXTURE0 + i)
            glBindTexture(kind, textures[i])
            for (p in intArrayOf(GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER)) glTexParameteri(kind, p, GL_LINEAR)
            for (p in intArrayOf(GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T)) glTexParameteri(kind, p, GL_CLAMP_TO_EDGE)
            if (i > 0) glTexImage2D(kind, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(4))
            glUniform1i(at(name), i)
        }
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        cameraTexture = SurfaceTexture(textures[0]).apply {
            setDefaultBufferSize(frame.width, frame.height)
            setOnFrameAvailableListener({ runCatching(::draw).onFailure { Log.e(TAG, "draw", it) } }, handler)
            input = Surface(this)
        }
    }

    private fun at(name: String) = glGetUniformLocation(program, name)

    private fun draw() {
        val camera = cameraTexture ?: return
        if (released) return
        glActiveTexture(GL_TEXTURE0)
        camera.updateTexImage()
        grab?.let { done -> grab = null; runCatching { readLuma(done) }.onFailure { Log.e(TAG, "grab", it) } }
        upload()

        photo?.let { (rotation, done) -> photo = null; done(runCatching { readPhoto(rotation) }.onFailure { Log.e(TAG, "photo", it) }.getOrNull()) }
        record?.let { if (camera.timestamp >= it.sinceNs) drawTo(it, 0, camera.timestamp) }
        preview?.let { drawTo(it, previewRotation, null) }
    }

    private fun upload() {
        val pic = thermal.picture
        if (pic !== shown && pic != null) {
            shown = pic
            glActiveTexture(GL_TEXTURE1)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, pic.w, pic.h, 0, GL_RED, GL_UNSIGNED_BYTE,
                ByteBuffer.allocateDirect(pic.shades.size).put(pic.shades).also { it.flip() })
            glUniform2f(at("heatSize"), pic.w.toFloat(), pic.h.toFloat())
        }
        val p = thermal.palette
        if (p != paletteShown) {
            paletteShown = p
            val b = ByteBuffer.allocateDirect(1024)
            for (c in p.colors) b.put((c shr 16).toByte()).put((c shr 8).toByte()).put(c.toByte()).put(-1)
            b.flip()
            glActiveTexture(GL_TEXTURE2)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 256, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, b)
        }
        if (thermal.hud.version != hudVersion) thermal.hud.with { bitmap, rotation ->
            hudVersion = thermal.hud.version
            hudRotation = rotation
            glActiveTexture(GL_TEXTURE3)
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        }

        val live = thermal.image != null
        val inset = if (thermal.aligning && live) thermal.inset(frame) else null
        val toThermal = if (inset == null && live && !thermal.aligning) thermal.overlay() else null
        val mode = if (toThermal == null) 0 else thermal.mode.ordinal
        glUniform1i(at("mode"), mode)
        glUniform1f(at("opacity"), thermal.opacity)
        glUniform1f(at("showLabels"), if (live) 1f else 0f)
        glUniform2f(at("texel"), 1.5f / 1920, 1.5f / 1920 * frame.width / frame.height)
        toThermal?.let { o ->
            glUniformMatrix3fv(at("toThermal"), 1, false, o.far.gl(), 0)
            glUniform3f(at("shift"), o.shift[0].toFloat(), o.shift[1].toFloat(), o.shift[2].toFloat())
            glUniform1f(at("diopters"), o.diopters.toFloat())
            glUniform4f(at("grid"), o.gridX[0], o.gridX[1], o.gridY[0], o.gridY[1])
            glUniform1f(at("useGrid"), if (o.field != null) 1f else 0f)
            o.field?.let { f ->
                glActiveTexture(GL_TEXTURE4)
                val b = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder()).asFloatBuffer().put(f.diopters); b.flip()
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R16F, ZoneField.N, ZoneField.N, 0, GL_RED, GL_FLOAT, b)
            }
        }
        val box = inset?.first
        glUniform4f(at("inset"), box?.left ?: 2f, box?.top ?: 2f, box?.right ?: 2f, box?.bottom ?: 2f)
        inset?.let { glUniformMatrix3fv(at("insetToThermal"), 1, false, it.second.gl(), 0) }
    }

    private fun drawTo(t: Target, rotation: Int, timeNs: Long?) {
        val surface = t.egl ?: run {
            // The camera may take a moment to let go of a surface it was drawing to itself.
            val s = runCatching { EGL14.eglCreateWindowSurface(display, config, t.surface, intArrayOf(EGL14.EGL_NONE), 0) }.getOrNull()
            if (s == null || s == EGL14.EGL_NO_SURFACE) {
                EGL14.eglGetError()
                if (++t.misses == 90) onError(if (timeNs != null) "Could not draw into the video" else "Could not draw the preview")
                return
            }
            t.egl = s
            EGL14.eglMakeCurrent(display, s, s, context)
            // Never hold up the video for the screen's refresh.
            EGL14.eglSwapInterval(display, 0)
            s
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) { drop(t); return }
        val size = IntArray(2)
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, size, 1)
        quad(size[0], size[1], rotation, flip = false)
        if (timeNs != null) EGLExt.eglPresentationTimeANDROID(display, surface, timeNs)
        if (!EGL14.eglSwapBuffers(display, surface)) drop(t)
    }

    /** Draws the whole picture, turned clockwise by [rotation] from the sensor's orientation. */
    private fun quad(w: Int, h: Int, rotation: Int, flip: Boolean) {
        val data = FloatArray(24)
        for (i in 0..3) {
            val x = (i % 2).toFloat(); val y = (i / 2).toFloat() // from the top left
            val (u, v) = VideoMath.uprightToSensor(x, y, rotation)
            val (lx, ly) = VideoMath.sensorToUpright(u, v, hudRotation)
            floatArrayOf(x * 2 - 1, if (flip) y * 2 - 1 else 1 - y * 2, u, v, lx, ly).copyInto(data, i * 6)
        }
        val b = ByteBuffer.allocateDirect(96).order(ByteOrder.nativeOrder()).asFloatBuffer().put(data)
        for (i in 0..2) {
            b.position(i * 2)
            glVertexAttribPointer(i, 2, GL_FLOAT, false, 24, b)
            glEnableVertexAttribArray(i)
        }
        glViewport(0, 0, w, h)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun readPhoto(rotation: Int): Bitmap {
        val w = if (rotation % 180 == 0) frame.width else frame.height
        val h = if (rotation % 180 == 0) frame.height else frame.width
        val pixels = render(w, h, rotation)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(pixels) }
    }

    private fun readLuma(done: (FloatArray, Int, Int) -> Unit) {
        // upload() sets all of these again for the frame proper.
        glUniform1i(at("mode"), 0)
        glUniform1f(at("showLabels"), 0f)
        glUniform4f(at("inset"), 2f, 2f, 2f, 2f)
        val w = 320; val h = w * frame.height / frame.width
        val pixels = render(w * 3, h * 3, 0)
        // Averaging 3×3 keeps fine texture from turning into false edges.
        val luma = FloatArray(w * h)
        for (y in 0 until h * 3) for (x in 0 until w * 3) {
            val i = (y * w * 3 + x) * 4
            luma[y / 3 * w + x / 3] += ((pixels.get(i).toInt() and 255) * 0.299f + (pixels.get(i + 1).toInt() and 255) * 0.587f + (pixels.get(i + 2).toInt() and 255) * 0.114f) / 9
        }
        done(luma, w, h)
    }

    /** Draws into memory instead of onto a surface; RGBA, top row first. */
    private fun render(w: Int, h: Int, rotation: Int): ByteBuffer {
        val buffer = IntArray(1); val store = IntArray(1)
        glGenFramebuffers(1, buffer, 0); glGenRenderbuffers(1, store, 0)
        try {
            glBindRenderbuffer(GL_RENDERBUFFER, store[0])
            glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, w, h)
            glBindFramebuffer(GL_FRAMEBUFFER, buffer[0])
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, store[0])
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "photo buffer" }
            quad(w, h, rotation, flip = true) // OpenGL reads from the bottom up.
            val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
            return pixels
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glDeleteFramebuffers(1, buffer, 0); glDeleteRenderbuffers(1, store, 0)
        }
    }

    private companion object {
        const val TAG = "UniCam.Compositor"

        const val VERTEX = """#version 300 es
layout(location = 0) in vec2 position;
layout(location = 1) in vec2 sensor;
layout(location = 2) in vec2 label;
out highp vec2 uv;
out highp vec2 labelUv;
void main() { gl_Position = vec4(position, 0.0, 1.0); uv = sensor; labelUv = label; }
"""

        // Modes follow ThermalMode: 0 camera only, 1 overlay, 2 overlay with camera edges, 3 thermal only.
        const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 uv;
in vec2 labelUv;
uniform samplerExternalOES camera;
uniform sampler2D heat, palette, labels, distances;
uniform int mode;
uniform float opacity, showLabels;
uniform vec2 texel;
uniform mat3 toThermal, insetToThermal;
uniform vec3 shift;
uniform float diopters, useGrid;
uniform vec4 grid; // picture to grid: x scale and start, y scale and start
uniform vec4 inset;
out vec4 color;

uniform vec2 heatSize;

// Smooth (cubic B-spline) enlargement from four filtered reads, so single pixels do not show as blocks.
float smoothHeat(vec2 p) {
    p -= 0.5;
    vec2 f = fract(p), i = floor(p) + 0.5;
    vec2 w0 = (1.0 - f) * (1.0 - f) * (1.0 - f) / 6.0;
    vec2 w1 = 2.0 / 3.0 - 0.5 * f * f * (2.0 - f);
    vec2 w3 = f * f * f / 6.0;
    vec2 w2 = 1.0 - w0 - w1 - w3;
    vec2 g0 = w0 + w1, g1 = w2 + w3;
    vec2 a = (i - 1.0 + w1 / g0) / heatSize, b = (i + 1.0 + w3 / g1) / heatSize;
    return g0.y * (g0.x * texture(heat, a).r + g1.x * texture(heat, vec2(b.x, a.y)).r)
         + g1.y * (g0.x * texture(heat, vec2(a.x, b.y)).r + g1.x * texture(heat, b).r);
}
vec3 paint(vec2 p) { return texture(palette, vec2((smoothHeat(p) * 255.0 + 0.5) / 256.0, 0.5)).rgb; }
bool inside(vec2 p) { return all(greaterThanEqual(p, vec2(0.0))) && all(lessThanEqual(p, heatSize)); }
float luma(vec2 o) { return dot(texture(camera, uv + o * texel).rgb, vec3(0.299, 0.587, 0.114)); }

void main() {
    vec3 c = texture(camera, uv).rgb;
    if (mode > 0) {
        float away = useGrid > 0.5 ? max(texture(distances, uv * grid.xz + grid.yw).r + diopters, 0.0) : diopters;
        vec3 q = toThermal * vec3(uv, 1.0) - away * shift;
        vec2 p = q.xy / q.z;
        if (q.z > 0.0 && inside(p)) {
            vec3 h = paint(p);
            c = mode == 3 ? h : mix(c, h, opacity);
            if (mode == 2) {
                float gx = luma(vec2(1.0, 0.0)) - luma(vec2(-1.0, 0.0));
                float gy = luma(vec2(0.0, 1.0)) - luma(vec2(0.0, -1.0));
                c = mix(c, vec3(dot(h, vec3(0.333)) > 0.5 ? 0.0 : 1.0), clamp(length(vec2(gx, gy)) * 4.0 - 0.15, 0.0, 0.85));
            }
        } else if (mode == 3) c = vec3(0.0);
    }
    if (labelUv.x > inset.x && labelUv.y > inset.y && labelUv.x < inset.z && labelUv.y < inset.w)
        c = paint((insetToThermal * vec3(labelUv, 1.0)).xy);
    vec4 l = texture(labels, labelUv) * showLabels;
    color = vec4(c * (1.0 - l.a) + l.rgb, 1.0);
}
"""
    }
}
