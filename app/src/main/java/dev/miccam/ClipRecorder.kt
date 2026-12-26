package dev.miccam

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

data class VideoSpec(val codec: Codec, val width: Int, val height: Int, val fps: Int, val bitrate: Int, val hdr: Boolean) {
    fun format(): MediaFormat = MediaFormat.createVideoFormat(codec.mime, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (hdr) {
            setInteger(MediaFormat.KEY_PROFILE, if (codec == Codec.AV1) MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
                else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
        } else {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
    }

    companion object {
        private val encoders by lazy {
            val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
            // Software encoders cannot keep up with a phone camera; they are only a fallback for the emulator.
            all.filter { it.isHardwareAccelerated }.ifEmpty { all }
        }
        private fun caps(codec: Codec) = encoders.filter { e -> e.supportedTypes.any { it.equals(codec.mime, true) } }
            .map { it.getCapabilitiesForType(codec.mime) }

        fun supports(codec: Codec) = caps(codec).isNotEmpty()
        fun supports(codec: Codec, w: Int, h: Int, fps: Int) =
            caps(codec).any { it.videoCapabilities?.areSizeAndRateSupported(w, h, fps.toDouble()) == true }
        fun supportsHdr(codec: Codec): Boolean {
            val profile = when (codec) {
                Codec.HEVC -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                Codec.AV1 -> MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
                Codec.AVC -> return false
            }
            return caps(codec).any { c -> c.profileLevels.any { it.profile == profile } }
        }
        fun maxBitrateMbps(codec: Codec) =
            caps(codec).mapNotNull { it.videoCapabilities?.bitrateRange?.upper }.maxOrNull()?.div(1_000_000)?.coerceIn(20, 300) ?: 100
    }
}

/**
 * Encodes one clip. The video [inputSurface] exists from construction so it can be part of the camera session before
 * recording begins. All codec and file work happens on this object's own thread.
 */
@OptIn(UnstableApi::class)
class ClipRecorder(private val context: Context, val spec: VideoSpec) {
    data class Result(val uri: Uri?, val error: String?)

    private val thread = HandlerThread("recorder").apply { start() }
    private val handler = Handler(thread.looper)
    private val video: MediaCodec
    val inputSurface: Surface

    private var audio: MediaCodec? = null
    private var muxer: Mp4Muxer? = null
    private var file: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var rotation = 0
    private var onDone: ((Result) -> Unit)? = null

    lateinit var timeline: Timeline
        private set
    private val aligner = AudioAligner(AudioEngine.CHUNK_NS)
    @Volatile private var audioDelayNs = 0L

    private class Sample(val video: Boolean, val data: ByteBuffer, val ptsUs: Long, val flags: Int)
    private class Pcm(val data: ShortArray?, val ptsUs: Long) // null data = end of stream
    private val pending = ArrayDeque<Sample>()
    private val pcm = ArrayDeque<Pcm>()
    private val freeInputs = ArrayDeque<Int>()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var videoDone = false
    private var audioDone = false
    private var audioEnding = false
    private var finished = false
    private var videoSegment = -1
    private var clockFixNs: Long? = null
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L

    init {
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createEncoderByType(spec.codec.mime)
            codec.setCallback(VideoCallback(), handler)
            codec.configure(spec.format(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            video = codec
        } catch (e: Exception) {
            codec?.release()
            thread.quitSafely()
            throw e
        }
    }

    /** [onDone] runs on the recorder thread, once, however the recording ends. */
    fun start(rotationDegrees: Int, audioDelayMs: Int, onDone: (Result) -> Unit) {
        this.onDone = onDone
        rotation = rotationDegrees
        setAudioDelay(audioDelayMs)
        createFile()
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { a ->
            a.setCallback(AudioCallback(), handler)
            a.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AudioEngine.RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AudioEngine.CHUNK_FRAMES * 4)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        timeline = Timeline(System.nanoTime())
        // A first moment of silence makes the audio track exist at once, even if a Bluetooth mic is still connecting.
        handler.post { queueSilence(1, aligner.accept(0).ptsNs) }
        audio!!.start()
        video.start()
    }

    fun setAudioDelay(ms: Int) { audioDelayNs = ms * 1_000_000L }

    fun pause() = timeline.pause(System.nanoTime())

    fun resume() {
        timeline.resume(System.nanoTime())
        runCatching { video.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    /** Call once the camera has stopped sending frames to [inputSurface]. */
    fun stop() {
        timeline.stop(System.nanoTime())
        handler.post {
            if (finished) return@post
            runCatching { video.signalEndOfInputStream() }.onFailure { fail("Video encoder", it) }
        }
        // Late audio is still on its way, so allow for its delay before closing the track regardless.
        handler.postDelayed({ endAudio() }, 600 + audioDelayNs / 1_000_000)
        handler.postDelayed({ if (!finished) finish("The encoder did not finish cleanly") }, 5_000)
    }

    /** Frees a recorder that never got going, along with any empty file it made. */
    fun discard() {
        handler.post {
            if (finished) return@post
            finished = true
            runCatching { video.release() }
            runCatching { audio?.release() }
            runCatching { file?.close() }
            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            inputSurface.release()
            thread.quitSafely()
        }
    }

    // ---- Audio in ----

    fun onAudio(samples: ShortArray, timeNs: Long) {
        handler.post {
            if (finished || audioEnding) return@post
            val t = timeNs - audioDelayNs
            timeline.stopNs?.let { if (t >= it) return@post endAudio() }
            val pos = timeline.map(t) ?: return@post
            val step = aligner.accept(pos.outNs)
            if (step.drop) return@post
            queueSilence(step.silentChunks, step.ptsNs)
            pcm += Pcm(samples, (step.ptsNs + step.silentChunks * AudioEngine.CHUNK_NS) / 1000)
            feedAudio()
        }
    }

    private fun queueSilence(chunks: Int, fromNs: Long) {
        for (i in 0 until chunks) pcm += Pcm(SILENCE, (fromNs + i * AudioEngine.CHUNK_NS) / 1000)
        feedAudio()
    }

    private fun endAudio() {
        if (audioEnding || finished) return
        audioEnding = true
        pcm += Pcm(null, aligner.nextNs / 1000)
        feedAudio()
    }

    private fun feedAudio() {
        val a = audio ?: return
        while (freeInputs.isNotEmpty() && pcm.isNotEmpty()) {
            val index = freeInputs.removeFirst()
            val chunk = pcm.removeFirst()
            if (chunk.data == null) {
                a.queueInputBuffer(index, 0, 0, chunk.ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } else {
                val buf = a.getInputBuffer(index)!!
                buf.clear()
                buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(chunk.data)
                a.queueInputBuffer(index, 0, chunk.data.size * 2, chunk.ptsUs, 0)
            }
        }
    }

    // ---- Encoded output ----

    private inner class AudioCallback : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (finished) return
            freeInputs += index
            guard("Audio encoder") { feedAudio() }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guard("Audio encoder") {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val pts = maxOf(info.presentationTimeUs, lastAudioUs + 1, 0)
                lastAudioUs = pts
                write(false, codec.getOutputBuffer(index)!!, info, pts)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { audioDone = true; maybeFinish() }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = guard("File") { audioFormat = format; maybeStartMuxer() }
        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = fail("Audio encoder", e)
    }

    private inner class VideoCallback : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guard("Video encoder") {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val pos = timeline.map(toMonotonic(info.presentationTimeUs * 1000))
                // After each cut the first frame kept has to be a keyframe, or it would reference frames that are gone.
                if (pos != null && (pos.segment == videoSegment || key)) {
                    videoSegment = pos.segment
                    val pts = maxOf(pos.outNs / 1000, lastVideoUs + 1)
                    lastVideoUs = pts
                    write(true, codec.getOutputBuffer(index)!!, info, pts)
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { videoDone = true; maybeFinish() }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = guard("File") { videoFormat = format; maybeStartMuxer() }
        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = fail("Video encoder", e)
    }

    /** The session asks for monotonic timestamps, but correct for a camera that stamps with the boot clock anyway. */
    private fun toMonotonic(ns: Long): Long {
        val fix = clockFixNs ?: run {
            val now = System.nanoTime()
            val boot = SystemClock.elapsedRealtimeNanos()
            (if (abs(ns - now) > 1_000_000_000L && abs(ns - boot) < 1_000_000_000L) now - boot else 0L).also { clockFixNs = it }
        }
        return ns + fix
    }

    private fun write(isVideo: Boolean, data: ByteBuffer, info: MediaCodec.BufferInfo, ptsUs: Long) {
        data.position(info.offset).limit(info.offset + info.size)
        // media3 flag values match MediaCodec's for keyframes; nothing else is relevant to a sample.
        val flags = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
        val m = muxer
        if (m != null) {
            m.writeSampleData(if (isVideo) videoTrack else audioTrack, data, BufferInfo(ptsUs, info.size, flags))
        } else {
            val copy = ByteBuffer.allocateDirect(info.size).put(data).also { it.flip() }
            pending += Sample(isVideo, copy, ptsUs, flags)
        }
    }

    private fun maybeStartMuxer() {
        val vf = videoFormat ?: return
        val af = audioFormat ?: return
        if (muxer != null) return
        val m = Mp4Muxer.Builder(SeekableMuxerOutput.of(ParcelFileDescriptor.AutoCloseOutputStream(file!!))).build()
        videoTrack = m.addTrack(MediaFormatUtil.createFormatFromMediaFormat(vf))
        audioTrack = m.addTrack(MediaFormatUtil.createFormatFromMediaFormat(af))
        // Mp4Muxer ignores the rotation in the track format; this entry is what it writes to the file.
        m.addMetadataEntry(Mp4OrientationData(rotation))
        muxer = m
        while (pending.isNotEmpty()) pending.removeFirst().let {
            m.writeSampleData(if (it.video) videoTrack else audioTrack, it.data, BufferInfo(it.ptsUs, it.data.remaining(), it.flags))
        }
    }

    // ---- Finishing ----

    private inline fun guard(what: String, block: () -> Unit) {
        if (finished) return
        try { block() } catch (e: Exception) { fail(what, e) }
    }

    private fun fail(what: String, e: Throwable) {
        Log.e(TAG, "$what failed", e)
        finish("$what failed: ${e.message ?: e.javaClass.simpleName}")
    }

    private fun maybeFinish() { if (videoDone && audioDone) finish(null) }

    private fun finish(error: String?) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        runCatching { video.release() }
        runCatching { audio?.release() }
        inputSurface.release()
        var problem = error
        val hasVideo = lastVideoUs >= 0 && muxer != null
        val m = muxer
        if (m != null) runCatching { m.close() }.onFailure { Log.e(TAG, "close", it); problem = problem ?: "Could not finalize the file: ${it.message}" }
        else runCatching { file?.close() }
        val target = uri
        val resolver = context.contentResolver
        val saved = if (hasVideo && target != null) runCatching {
            resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            target
        }.getOrNull() else {
            // Nothing was ever recorded into it.
            target?.let { runCatching { resolver.delete(it, null, null) } }
            problem = problem ?: "No video frames were received"
            null
        }
        onDone?.invoke(Result(saved, problem))
        thread.quitSafely()
    }

    private fun createFile() {
        val name = "MicCam_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")) + ".mp4"
        val resolver = context.contentResolver
        val target = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/MicCam")
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.IS_PENDING, 1)
        })) { "Could not create a file" }
        uri = target
        file = checkNotNull(resolver.openFileDescriptor(target, "rw")) { "Could not open the file" }
    }

    private companion object {
        const val TAG = "MicCam.Recorder"
        val SILENCE = ShortArray(AudioEngine.CHUNK_FRAMES * 2)
    }
}
